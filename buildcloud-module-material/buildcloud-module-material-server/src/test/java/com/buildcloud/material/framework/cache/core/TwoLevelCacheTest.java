package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
/**
 * {@link TwoLevelCache} 的单测（**不起 Spring、不连 Redis**）
 *
 * 覆盖验收要求的三张防护网：
 * 1. 命中率可见（Caffeine `recordStats` → `hitCount` 增加）；
 * 2. 防击穿（并发 10 线程只回源 1 次 DB）；
 * 3. 防穿透（不存在的 id 缓存 60s 空值，第二次不打 DB）；
 * 4. 防雪崩（TTL 带随机抖动）；
 * 5. 逻辑过期（过期瞬间先返回旧值，后台单飞重建）。
 *
 * 并发语义靠 {@link InMemoryRedisson}（真实互斥）而不是 Mockito 的"永远返回 true"，
 * 理由见该类的类注释。
 *
 * @author buildcloud
 */
public class TwoLevelCacheTest {

    private static final String KEY = MaterialCacheKeys.material(1L);

    private static final String NULL_KEY = MaterialCacheKeys.materialNull(1L);

    private MaterialCacheProperties properties;

    private InMemoryRedisson redis;

    private RedissonClient client;

    @BeforeEach
    public void setUp() {
        properties = InMemoryRedisson.defaultProperties();
        redis = InMemoryRedisson.create();
        client = redissonClientProxy(redis);
        redis.clear();
    }

    // ========== 一、两级缓存基本行为（验收：Caffeine stats 可见） ==========

    @Test
    public void testGet_firstMissThenHit_caffeineHitCountShouldIncrease() {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        AtomicInteger loadCount = new AtomicInteger();

        String first = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "MATERIAL-1";
        });
        assertEquals("MATERIAL-1", first);
        assertEquals(1, loadCount.get(), "首次查询应回源 1 次");
        assertEquals(1, cache.localStats().missCount(), "首次查询应记 1 次一级缓存未命中");

        String second = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "WRONG";
        });
        assertEquals("MATERIAL-1", second, "第二次应返回一级缓存里的值");
        assertEquals(1, loadCount.get(), "第二次**不应**再回源");
        assertEquals(1, cache.localStats().hitCount(), "第二次应记 1 次一级缓存命中");
        assertEquals(0.5D, cache.localStats().hitRate(), 1e-9, "1 命中 / 2 请求 = 0.5");
        System.out.printf("[命中率] hitCount=%d missCount=%d hitRate=%.2f%n",
                cache.localStats().hitCount(), cache.localStats().missCount(), cache.localStats().hitRate());
    }

    @Test
    public void testGet_firstLevelMissSecondLevelHit_shouldNotQueryDb() {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        // 模拟"另一个实例已经加载过"：直接往二级缓存写一份
        redis.bucket(KEY).set(new LogicalExpireValue<>("MATERIAL-1",
                System.currentTimeMillis() + 300_000), 600, TimeUnit.SECONDS);

        AtomicInteger loadCount = new AtomicInteger();
        String value = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "WRONG";
        });
        assertEquals("MATERIAL-1", value);
        assertEquals(0, loadCount.get(), "二级缓存命中时不应回源 DB");

        // 二级命中后应回填一级 → 第三次是一级命中
        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "WRONG";
        });
        assertEquals(1, cache.localStats().hitCount(), "二级命中后应回填一级：第二次查询为一级命中");
    }

    // ========== 二、防穿透（空值缓存 60s） ==========

    @Test
    public void testGet_notExists_shouldCacheNullFor60sAndNotHitDbTwice() {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        AtomicInteger loadCount = new AtomicInteger();

        assertNull(cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return null;
        }));
        assertEquals(1, loadCount.get(), "第一次查不存在的 id 应回源 1 次");

        assertNull(cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "WRONG";
        }));
        assertEquals(1, loadCount.get(), "第二次查不存在的 id 不应再回源（空值缓存生效）");

        assertTrue(redis.hasBucket(NULL_KEY), "空值哨兵应写入二级缓存（跨实例共享）");
        long ttl = redis.ttl(NULL_KEY);
        assertTrue(ttl > 0 && ttl <= 60_000, "空值哨兵 TTL 应 <= 60s，实际=" + ttl);
        System.out.printf("[防穿透] 首次回源=1 次，第二次=0 次，空值哨兵 TTL=%dms%n", ttl);
    }

    // ========== 三、防击穿（并发 10 线程只回源 1 次） ==========

    @Test
    public void testGet_concurrent10Threads_shouldLoadDbOnlyOnce() throws Exception {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        AtomicInteger loadCount = new AtomicInteger();
        int threads = 10;

        List<String> results = runConcurrently(threads, () -> {
            String value = cache.get(KEY, NULL_KEY, k -> {
                loadCount.incrementAndGet();
                // 模拟真实 DB 查询耗时：放大竞态窗口，否则线程跑太快，用例会"恰好"通过而证明不了锁
                sleepQuietly(200);
                return "MATERIAL-1";
            });
            return value == null ? "<null>" : value;
        });

        assertEquals(threads, results.size(), "10 个线程都应拿到结果");
        assertTrue(results.stream().allMatch("MATERIAL-1"::equals), "所有线程都应拿到正确物料");
        assertEquals(1, loadCount.get(),
                "10 线程并发查同一空缓存 key，**只应回源 1 次 DB**，实际 " + loadCount.get() + " 次");
        System.out.printf("[防击穿] 10 线程并发，回源 DB 次数=%d%n", loadCount.get());
    }

    @Test
    public void testGet_whenLockNotAcquired_shouldStillReturnValue() throws Exception {
        // 专门的"抢不到锁"路径：mock 一个永远抢不到锁的 Redisson
        RedissonClient clientWithoutLock = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(clientWithoutLock.getLock(anyString())).thenReturn(lock);
        @SuppressWarnings("unchecked")
        RBucket<LogicalExpireValue<String>> bucket = mock(RBucket.class);
        when(clientWithoutLock.<LogicalExpireValue<String>>getBucket(anyString())).thenReturn(bucket);
        when(bucket.get()).thenReturn(null);
        when(bucket.isExists()).thenReturn(false);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        TwoLevelCache<String> cache = new TwoLevelCache<>("material", clientWithoutLock, properties);
        AtomicInteger loadCount = new AtomicInteger();
        String value = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "MATERIAL-1";
        });
        // 语义：抢不到锁也不能让请求失败/永久阻塞 —— 直接自己回源（可用性优先）
        assertEquals("MATERIAL-1", value);
        assertEquals(1, loadCount.get(), "没抢到锁时应直接回源 1 次，而不是返回 null 或抛错");
    }

    // ========== 四、防雪崩（TTL 抖动） ==========

    @Test
    public void testWriteRemote_ttlShouldBeJitteredWithinBaseAndJitter() {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        List<Long> ttls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long id = 1000L + i;
            String key = MaterialCacheKeys.material(id);
            String nullKey = MaterialCacheKeys.materialNull(id);
            cache.get(key, nullKey, k -> "V" + id);
            ttls.add(redis.ttl(key));
        }
        for (Long ttl : ttls) {
            assertTrue(ttl >= 599_000 && ttl <= 660_000, "TTL 应落在 600s~660s，实际=" + ttl);
        }
        long distinct = ttls.stream().distinct().count();
        assertTrue(distinct > 1, "20 次写入应产生不同的 TTL（证明抖动真的生效），实际 distinct=" + distinct);
        System.out.printf("[防雪崩] 20 次写入的 TTL 有 %d 种取值，示例=%s%n", distinct, ttls.subList(0, 5));
    }

    // ========== 五、逻辑过期（先返回旧值，后台单飞重建） ==========

    @Test
    public void testGet_logicallyExpired_shouldReturnStaleValueThenRebuildAsync() throws Exception {
        ControllableClock clock = new ControllableClock(System.currentTimeMillis());
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties, clock);
        AtomicInteger loadCount = new AtomicInteger();

        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "OLD";
        });
        assertEquals(1, loadCount.get());

        // 拨到 301 秒之后（逻辑过期），清一级缓存模拟"另一实例的一级缓存"
        clock.advanceSeconds(301);
        cache.localClear();

        String value = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            sleepQuietly(500);
            return "NEW";
        });
        assertEquals("OLD", value, "逻辑过期后应**立即**返回旧值，不能阻塞等重建");
        awaitCondition(() -> loadCount.get() >= 2, 5_000, "后台应异步重建一次");
        // 异步重建是"投递任务 → 后台线程抢锁 → 回源 → 写二级 → 回填一级 → 释放锁"，
        // loadCount++ 发生在**回源时**，之后就只剩三次 Redis 往返（读、写、释放锁）。
        // 所以这里再等二级缓存里的值真的变成 NEW，而不是"回源计数 +1 就断言"——
        // 这是本用例第一版踩到的坑：计数器先涨、写入后到，断言读到的是旧值（假红）。
        awaitCondition(() -> {
            Object cached = redis.bucket(KEY).get();
            return cached instanceof LogicalExpireValue<?> logical && "NEW".equals(logical.getData());
        }, 5_000, "重建应把二级缓存刷新为 NEW");

        LogicalExpireValue<String> rebuilt = (LogicalExpireValue<String>) redis.bucket(KEY).get();
        assertNotNull(rebuilt, "重建后二级缓存应仍有值");
        assertEquals("NEW", rebuilt.getData(), "重建后二级缓存里的数据应已更新为 NEW");
        assertEquals(2, loadCount.get(), "总回源次数应为 2（首轮 1 + 重建 1）");
        System.out.printf("[逻辑过期] 过期瞬间返回旧值=OLD → 后台重建 → 二级缓存已刷新为 %s，总回源=%d%n",
                rebuilt.getData(), loadCount.get());
    }

    @Test
    public void testGet_logicallyExpiredThenAdvanceAgain_shouldServeFreshValue() throws Exception {
        // 承接上一个用例：再拨一个逻辑周期，确认"重建写下的新值"在下一个周期后会被再次重建
        ControllableClock clock = new ControllableClock(System.currentTimeMillis());
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties, clock);
        AtomicInteger loadCount = new AtomicInteger();
        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "V1";
        });
        clock.advanceSeconds(301);
        cache.localClear();
        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "V2";
        });
        awaitCondition(() -> loadCount.get() >= 2, 5_000, "第一轮重建应完成");
        // 再拨 301 秒：第一轮重建写下的值（expireAt = 本轮时刻 + 300s）也应过期
        clock.advanceSeconds(301);
        cache.localClear();
        String value = cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "V3";
        });
        assertEquals("V2", value, "第二个周期应先返回上一版的值 V2");
        awaitCondition(() -> loadCount.get() >= 3, 5_000, "第二轮重建应完成");
        assertEquals("V3", ((LogicalExpireValue<String>) redis.bucket(KEY).get()).getData(),
                "第二轮重建后二级缓存应更新为 V3（证明重建不是一次性的）");
        System.out.printf("[逻辑过期-多轮] 总回源=%d，二级缓存最终值=%s%n", loadCount.get(),
                ((LogicalExpireValue<String>) redis.bucket(KEY).get()).getData());
    }

    @Test
    public void testGet_concurrent10ThreadsOnLogicallyExpiredKey_shouldRebuildOnlyOnce() throws Exception {
        ControllableClock clock = new ControllableClock(System.currentTimeMillis());
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties, clock);
        AtomicInteger loadCount = new AtomicInteger();
        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "OLD";
        });
        clock.advanceSeconds(301);
        cache.localClear();

        List<String> results = runConcurrently(10, () -> {
            String v = cache.get(KEY, NULL_KEY, k -> {
                loadCount.incrementAndGet();
                sleepQuietly(300);
                return "NEW";
            });
            return v == null ? "<null>" : v;
        });
        assertTrue(results.stream().allMatch("OLD"::equals), "过期瞬间 10 个线程都应立刻拿到旧值");

        awaitCondition(() -> loadCount.get() >= 2, 5_000, "后台应重建一次");
        sleepQuietly(500); // 再等一会儿，确认没有别的线程补刀
        assertEquals(2, loadCount.get(),
                "10 线程同时命中逻辑过期的 key：只应有 1 次重建（首轮 1 + 重建 1 = 2），实际 " + loadCount.get());
        System.out.printf("[逻辑过期并发] 10 线程，总回源=%d（首轮1 + 重建1）%n", loadCount.get());
    }

    // ========== 六、清缓存 ==========

    @Test
    public void testEvict_shouldRemoveBothLevels() {
        TwoLevelCache<String> cache = new TwoLevelCache<>("material", client, properties);
        AtomicInteger loadCount = new AtomicInteger();
        cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "V1";
        });
        cache.evict(KEY, NULL_KEY);
        assertNotNull(cache.get(KEY, NULL_KEY, k -> {
            loadCount.incrementAndGet();
            return "V1";
        }), "清缓存后应能重新加载");
        assertEquals(2, loadCount.get(), "清缓存后应重新回源（两级都被删掉了）");
    }

    // ========== 测试工具 ==========

    private interface Task {
        String run() throws Exception;
    }

    private static List<String> runConcurrently(int threads, Task task) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<String> results = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        results.add(task.run());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        results.add("<error:" + e.getClass().getSimpleName() + ">");
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "线程应全部就绪");
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "并发任务应在 30 秒内完成");
        } finally {
            pool.shutdownNow();
        }
        return results;
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMillis,
                                       String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new AssertionError("等待条件超时：" + message);
    }

    private static void sleepQuietly(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 把 {@link InMemoryRedisson} 适配成 {@link RedissonClient}（JDK 动态代理）
     *
     * 只实现本类用到的 3 个方法，其余方法调用直接抛 `UnsupportedOperationException`——
     * 这是刻意的：**替身不该假装什么都能做**，一旦生产代码用到了替身没实现的 API，
     * 用例会立刻红，而不是静默返回 null 让缺陷溜过去。
     */
    @SuppressWarnings("unchecked")
    private static RedissonClient redissonClientProxy(InMemoryRedisson redis) {
        return (RedissonClient) Proxy.newProxyInstance(RedissonClient.class.getClassLoader(),
                new Class<?>[]{RedissonClient.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getBucket" -> bucketProxy(redis.bucket((String) args[0]));
                    case "getLock" -> lockProxy(redis.lock((String) args[0]));
                    case "getBloomFilter" -> throw new UnsupportedOperationException("本测试不涉及布隆过滤器");
                    case "toString" -> "InMemoryRedissonClient";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("InMemoryRedisson 未实现：" + method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private static RBucket<Object> bucketProxy(InMemoryRedisson.InMemoryRBucket<Object> bucket) {
        return (RBucket<Object>) Proxy.newProxyInstance(RBucket.class.getClassLoader(),
                new Class<?>[]{RBucket.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "set" -> {
                        if (args.length == 3) {
                            bucket.set(args[0], (Long) args[1], (TimeUnit) args[2]);
                        } else {
                            bucket.set(args[0]);
                        }
                        yield null;
                    }
                    case "get" -> bucket.get();
                    case "isExists" -> bucket.isExists();
                    case "delete" -> bucket.delete();
                    case "remainTimeToLive" -> bucket.remainTimeToLive();
                    case "toString" -> "InMemoryRBucket";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("InMemoryRBucket 未实现：" + method.getName());
                });
    }

    private static RLock lockProxy(InMemoryRedisson.InMemoryLock lock) {
        return (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(),
                new Class<?>[]{RLock.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "tryLock" -> lock.tryLock((Long) args[0], (Long) args[1], (TimeUnit) args[2]);
                    case "unlock" -> {
                        lock.unlock();
                        yield null;
                    }
                    case "unlockAsync" -> lock.unlockAsync();
                    case "isHeldByCurrentThread" -> lock.isHeldByCurrentThread();
                    case "getName" -> lock.getName();
                    case "toString" -> "InMemoryLock(" + lock.getName() + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("InMemoryLock 未实现：" + method.getName());
                });
    }

    /**
     * 可控时钟
     */
    static class ControllableClock implements TwoLevelCache.Clock {

        private volatile long now;

        ControllableClock(long now) {
            this.now = now;
        }

        void advanceSeconds(long seconds) {
            this.now += seconds * 1000;
        }

        @Override
        public long nowMillis() {
            return now;
        }

    }

}
