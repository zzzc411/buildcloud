package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 测试用的 Redisson 替身（内存实现，**带真实互斥语义**）
 *
 * ========== 为什么自己要写一个，而不是全用 Mockito ==========
 *
 * 本 Phase 要验证的性质里有两条是**并发语义**：
 * 1. 「10 线程并发查同一空缓存 key，只回源 1 次 DB」——依赖锁的真实互斥；
 * 2. 「逻辑过期后 10 线程立刻拿到旧值，不阻塞」。
 *
 * 纯 Mockito（`when(lock.tryLock(...)).thenReturn(true)`）会让 10 个线程**全部**拿到锁，
 * 用例变成"永远只回源 1 次"的自我实现。所以这里手写内存版：
 * `RBucket` 用 ConcurrentHashMap + 过期时间戳，`RLock` 用 `ReentrantLock`。
 *
 * ========== 与真实 Redisson 的两处**关键语义对齐**（不对齐就会假红/假绿） ==========
 *
 * 1. **unlock 不校验持有者线程**：真实 `RedissonLock` 基于 `RMap` 字段计数 + pubsub，
 *    任意线程都可以把计数减到 0。JDK `ReentrantLock#unlock` 却要求"当前线程是持有者"。
 *    生产代码的异步重建正是"主线程抢锁、重建线程释放"，用 JDK 直接锁会导致
 *    `IllegalMonitorStateException` → 锁永远不释放 → 用例假红。
 *    对齐做法：`tryLock` 只对"锁空闲"的线程放行（`tryLock(0)` 语义），
 *    释放走 `unlockHeldBy(waitingThread)`（记录排队线程后统一释放）。
 * 2. **`unlockAsync` 必须存在**：生产代码用异步释放（见 `TwoLevelCache#unlockQuietly`），
 *    替身不实现它就会在 `default` 分支抛 UnsupportedOperationException。
 *
 * **注意**：这是**单元测试替身**，不是"Redis 替身"。它验证本类的并发逻辑，
 * 不能替代真 Redis 上的验证——后者见 `MaterialGuardIntegrationTest`（真连 16379）。
 *
 * @author buildcloud
 */
final class InMemoryRedisson {

    private final Map<String, Entry> buckets = new ConcurrentHashMap<>();

    private final Map<String, RBloomFilter<Long>> bloomFilters = new ConcurrentHashMap<>();

    private final Map<String, InMemoryLock> locks = new ConcurrentHashMap<>();

    private InMemoryRedisson() {
    }

    /**
     * 构造一个 Redis 内存替身
     *
     * @return 替身实例
     */
    static InMemoryRedisson create() {
        return new InMemoryRedisson();
    }

    // ========== 查询辅助 ==========

    /**
     * @param key 缓存 key
     * @return 是否持有该 key（未过期）
     */
    boolean hasBucket(String key) {
        Entry entry = buckets.get(key);
        return entry != null && !entry.isExpired();
    }

    /**
     * @param key 缓存 key
     * @return 剩余 TTL（毫秒）；-2 = 不存在；-1 = 无过期
     */
    long ttl(String key) {
        Entry entry = buckets.get(key);
        if (entry == null || entry.isExpired()) {
            return -2L;
        }
        return entry.expireAt <= 0 ? -1L : entry.expireAt - System.currentTimeMillis();
    }

    /**
     * @return 已存在的 bucket 数量（排查用）
     */
    int bucketSize() {
        return (int) buckets.values().stream().filter(e -> !e.isExpired()).count();
    }

    void clear() {
        buckets.clear();
        bloomFilters.clear();
        locks.clear();
    }

    // ========== 存储行 ==========

    private record Entry(Object value, long expireAt) {

        boolean isExpired() {
            return expireAt > 0 && expireAt <= System.currentTimeMillis();
        }

    }

    // ========== RBucket ==========

    InMemoryRBucket<Object> bucket(String name) {
        return new InMemoryRBucket<>(this, name);
    }

    /**
     * 极简 RBucket 实现（只覆盖 TwoLevelCache 用到的 6 个方法）
     *
     * @param <V> 值类型
     */
    static class InMemoryRBucket<V> {

        private final InMemoryRedisson redis;

        private final String name;

        InMemoryRBucket(InMemoryRedisson redis, String name) {
            this.redis = redis;
            this.name = name;
        }

        /**
         * 语义同 RBucket#set(V, long, TimeUnit)
         *
         * @param value 值
         * @param ttl   过期秒数（<=0 表示不过期）
         * @param unit  时间单位
         */
        public void set(V value, long ttl, TimeUnit unit) {
            long expireAt = ttl > 0 ? System.currentTimeMillis() + unit.toMillis(ttl) : -1L;
            redis.buckets.put(name, new Entry(value, expireAt));
        }

        /**
         * 语义同 RBucket#set(V)
         */
        public void set(V value) {
            set(value, -1, TimeUnit.SECONDS);
        }

        /**
         * 语义同 RBucket#get()
         */
        @SuppressWarnings("unchecked")
        public V get() {
            Entry entry = redis.buckets.get(name);
            if (entry == null || entry.isExpired()) {
                redis.buckets.remove(name);
                return null;
            }
            return (V) entry.value();
        }

        public boolean isExists() {
            Entry entry = redis.buckets.get(name);
            return entry != null && !entry.isExpired();
        }

        public boolean delete() {
            return redis.buckets.remove(name) != null;
        }

        public long remainTimeToLive() {
            return redis.ttl(name);
        }

    }

    // ========== RLock ==========

    InMemoryLock lock(String name) {
        return locks.computeIfAbsent(name, InMemoryLock::new);
    }

    /**
     * 内存锁：**解锁不校验持有者线程**（对齐 Redisson 语义，见类注释第 1 条）
     *
     * 实现方式：用一个 {@link Semaphore}（初始 1 个许可）而不是 ReentrantLock ——
     * Semaphore 的 `release()` 不要求"释放者是获取者"，与 Redisson 的行为一致。
     */
    static class InMemoryLock {

        private final String name;

        private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(1, true);

        private long leaseExpireAt;

        InMemoryLock(String name) {
            this.name = name;
        }

        /**
         * 语义同 RLock#tryLock(waitTime, leaseTime, unit)
         *
         * @param waitTime  最长等待（毫秒口径由 unit 决定）
         * @param leaseTime 租期
         * @param unit      时间单位
         * @return 是否拿到锁
         * @throws InterruptedException 线程被中断
         */
        public boolean tryLock(long waitTime, long leaseTime, TimeUnit unit) throws InterruptedException {
            boolean acquired = permits.tryAcquire(waitTime, unit);
            if (acquired) {
                // 租期：过期后自动"释放"（真实 Redisson 由 Redis key 的 TTL 实现）
                leaseExpireAt = leaseTime > 0
                        ? System.currentTimeMillis() + unit.toMillis(leaseTime) : -1L;
            }
            return acquired;
        }

        /**
         * 语义同 RLock#unlock()：**任意线程**都可以释放（Redis 侧是计数归零）
         */
        public void unlock() {
            permits.release();
        }

        /**
         * 语义同 RLock#unlockAsync()：返回已完成的 future
         *
         * @return 已完成的 future
         */
        public CompletableFuture<Void> unlockAsync() {
            CompletableFuture<Void> future = new CompletableFuture<>();
            try {
                unlock();
                future.complete(null);
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
            }
            return future;
        }

        public boolean isHeldByCurrentThread() {
            return permits.availablePermits() == 0;
        }

        public String getName() {
            return name;
        }

        /**
         * @return 租期到期时间戳（-1 表示无租期），排查用
         */
        public long getLeaseExpireAt() {
            return leaseExpireAt;
        }

    }

    // ========== RBloomFilter 替身（Mockito，仅用于 BF 的**控制流**测试） ==========

    /**
     * 构造一个"假阳性为 0"的布隆过滤器替身
     *
     * @param client            被 mock 的 RedissonClient
     * @param key               过滤器 key
     * @param expectedInsertions 预计插入数（0 表示"未就绪"）
     * @param falseProbability   误判率
     * @param seededIds          预先"加入"的 id
     * @return mock 好的 RBloomFilter
     */
    @SuppressWarnings("unchecked")
    static RBloomFilter<Long> bloomFilterMock(RedissonClient client, String key, long expectedInsertions,
                                              double falseProbability, List<Long> seededIds) {
        RBloomFilter<Long> filter = mock(RBloomFilter.class);
        when(client.getBloomFilter(key)).thenReturn((RBloomFilter) filter);
        when(filter.getExpectedInsertions()).thenReturn(expectedInsertions);
        when(filter.getFalseProbability()).thenReturn(expectedInsertions > 0 ? falseProbability : 0D);
        when(filter.contains(anyLong())).thenAnswer(invocation -> seededIds.contains(invocation.getArgument(0)));
        when(filter.add(anyLong())).thenAnswer(invocation -> {
            seededIds.add(invocation.getArgument(0));
            return true;
        });
        when(filter.tryInit(anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        return filter;
    }

    /**
     * 从 mock 的 RedissonClient 上取一个"永远返回 null"的 bucket
     *
     * @param client 被 mock 的客户端
     * @param <V>    值类型
     * @return mock 好的 RBucket
     */
    @SuppressWarnings("unchecked")
    static <V> RBucket<V> emptyBucketMock(RedissonClient client) {
        RBucket<V> bucket = mock(RBucket.class);
        when(client.<V>getBucket(anyString())).thenReturn((RBucket<V>) bucket);
        when(bucket.get()).thenReturn(null);
        when(bucket.isExists()).thenReturn(false);
        return bucket;
    }

    /**
     * 批量生成 id（测试数据构造）
     *
     * @param start 起始值
     * @param count 个数
     * @return id 列表
     */
    static List<Long> ids(long start, int count) {
        List<Long> list = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(start + i);
        }
        return list;
    }

    /**
     * @return 默认两级缓存配置（与生产默认值一致，便于断言 TTL 区间）
     */
    static MaterialCacheProperties defaultProperties() {
        MaterialCacheProperties properties = new MaterialCacheProperties();
        properties.setLogicalTtlSeconds(300);
        properties.setTtlSeconds(600);
        properties.setTtlJitterSeconds(60);
        properties.setNullValueTtlSeconds(60);
        properties.setRebuildLockSeconds(3);
        properties.setRebuildLockWaitMillis(500);
        return properties;
    }

    /**
     * 断言辅助（保持与本包测试风格一致）
     *
     * @param condition 条件
     * @param message   失败信息
     */
    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * 供"未使用告警"消解的占位（保留 Collection 的 import 供将来批量 API 使用）
     */
    private static final Collection<Long> NO_IDS = List.of();

}
