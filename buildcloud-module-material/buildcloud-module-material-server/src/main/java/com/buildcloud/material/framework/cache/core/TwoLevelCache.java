package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.lang.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 两级缓存（一级 Caffeine + 二级 Redis）的通用骨架（spec v1.2 §6.2）
 *
 * ========== 一张图说清三层防护网 ==========
 * <pre>
 * 读(key)
 *   ├─ L1 Caffeine 命中且未逻辑过期 → 返回（stats.hitCount++）
 *   ├─ L2 Redis 命中且未逻辑过期   → 回填 L1 → 返回
 *   ├─ L2 Redis 命中但**已**逻辑过期 → 返回旧值 + 异步「单飞」重建（防击穿）
 *   └─ 都没有（或只有空值哨兵）
 *        ├─ 抢 Redisson 锁（只让 1 个线程回源 DB）
 *        │    ├─ 抢到：回源 → 写 L2（TTL = 基线 + 随机抖动，防雪崩）→ 回填 L1（逻辑过期）
 *        │    │        回源结果为 null → 写**空值哨兵**（60s，防穿透）
 *        │    └─ 没抢到：短等一次 L2（重建方可能已写好），仍没有再自己回源
 *        └─ 记录 miss
 * </pre>
 *
 * ========== 为什么不直接用 Spring Cache 抽象（`@Cacheable`） ==========
 *
 * 1. 防击穿需要「逻辑过期 + 分布式锁重建」，Spring Cache 的 `sync=true` 只在**单 JVM 内**去重，
 *    多实例下 N 台机器仍然同时回源；
 * 2. 空值缓存需要**独立的短 TTL**，Spring Cache 的 TTL 是 cache 级统一配置；
 * 3. 验收要求「Caffeine stats 可读」（`recordStats()`），需要拿到 L1 的 `CacheStats` 对象，
 *    Spring Cache 把 Cache 藏在 CacheManager 后面，类型被擦成 `Cache`。
 *
 * 所以这里手写，但**刻意保持最小**：只依赖 Caffeine + Redisson 两个已托管坐标，
 * 不引入 Spring Cache 相关抽象（避免又多一层无法测试的间接）。
 *
 * ========== 可测试性 ==========
 *
 * 回源函数 `loader` 由调用方传入，单测用 Mockito 计数即可证明"10 个线程只回源 1 次"；
 * 时间源用 {@link #SystemClock} 可注入，逻辑过期用例不需要 sleep 300 秒。
 *
 * @param <T> 缓存载荷类型
 * @author buildcloud
 */
@Slf4j
public class TwoLevelCache<T> {

    /**
     * 空值哨兵的字符串字面量（写进二级缓存空值 key 的值）
     *
     * 用固定字符串而不是"存一个 null"：Redis 无法区分"key 不存在"与"key 存在但值为 null"，
     * 必须有一个可判定的占位值。
     */
    public static final String NULL_SENTINEL = "__NULL__";

    private final String name;

    private final RedissonClient redissonClient;

    private final MaterialCacheProperties properties;

    private final Clock clock;

    /**
     * 一级缓存：物理不过期（`expireAfter` 不设），失效完全靠 value 里的逻辑过期时间。
     *
     * `recordStats()` 是验收要求（"两级缓存命中率单测可见"）：不开启时
     * `cache.stats()` 全零，命中率永远是 0，等于没有可观测性。
     */
    private final Cache<String, LogicalExpireValue<T>> localCache;

    /**
     * key 维度锁：同一个 key 的并发回源在**本 JVM 内**也只放行一个线程。
     *
     * 为什么本 JVM 内还要再加一层？Redisson 锁是分布式锁，**同一线程可以重入**，
     * 但不同线程抢锁会产生 Redis 往返 + 最多 500ms 的等待，在热点 key 上（每秒上千次）
     * 这层 Redis 往返本身就是浪费。本地锁（`synchronized` 语义的细粒度锁）
     * 先在本机把并发收敛掉，只有"本机第一个线程"才去抢分布式锁。
     */
    private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();

    /**
     * 逻辑过期后的异步重建线程池（防击穿：返回旧值 + 后台重建，不阻塞请求）
     *
     * 用**定长**而非 Caffeine 线程池：重建是"回源一次 DB + 写一次 Redis"，
     * 4 个线程足以吸收抖动；无界队列会让回源积压掩盖 DB 变慢的问题（宁可拒绝也不要积压）。
     */
    private final ExecutorService rebuildExecutor;

    /**
     * 是否已被关闭（`@PreDestroy` 后异步重建不再投递，避免日志里刷 RejectedExecutionException）
     */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public TwoLevelCache(String name, RedissonClient redissonClient, MaterialCacheProperties properties) {
        this(name, redissonClient, properties, new SystemClock());
    }

    /**
     * 可注入时钟的构造器（单测用，避免 sleep 到逻辑过期）
     *
     * @param name           缓存名（仅用于日志与线程名，便于排查"是哪个缓存的锁在等"）
     * @param redissonClient Redisson 客户端
     * @param properties     配置
     * @param clock          时钟
     */
    public TwoLevelCache(String name, RedissonClient redissonClient, MaterialCacheProperties properties, Clock clock) {
        this.name = name;
        this.redissonClient = redissonClient;
        this.properties = properties;
        this.clock = clock;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "material-cache-rebuild-" + name);
            // 守护线程：不得拖住 JVM 退出（单测与优雅停机都会因此卡住）
            thread.setDaemon(true);
            return thread;
        };
        this.rebuildExecutor = Executors.newFixedThreadPool(4, factory);
        // 一级缓存条目被淘汰/失效时，同步回收它对应的 key 维度锁——
        // 否则 10000 个物料的锁对象会随进程一直增长（TTL 迭代下"物料永不淘汰"并不成立）。
        // 回收只移除**映射关系**；正在等锁的线程持有的是局部变量里的强引用，互斥性不受影响。
        this.localCache = Caffeine.newBuilder()
                .maximumSize(properties.getLocalMaxSize())
                .recordStats()
                .removalListener((String cacheKey, LogicalExpireValue<T> value, RemovalCause cause) -> {
                    if (cacheKey != null) {
                        keyLocks.remove(cacheKey);
                    }
                })
                .build();
    }

    // ========== 读 ==========

    /**
     * 读缓存，未命中则用 {@code loader} 回源（带防击穿/防雪崩/防穿透）
     *
     * @param key          缓存 key（由 {@code MaterialCacheKeys} 生成，禁止字面量拼接）
     * @param nullKey      空值哨兵 key
     * @param loader       回源函数，返回 null 表示"数据确实不存在"
     * @return 数据或 null
     */
    @Nullable
    public T get(String key, String nullKey, Function<String, T> loader) {
        // 1. 一级缓存
        LogicalExpireValue<T> local = localCache.getIfPresent(key);
        if (local != null && !isLogicalExpired(local)) {
            return local.getData();
        }

        // 2. 二级缓存
        LogicalExpireValue<T> remote = readRemote(key);
        if (remote != null) {
            if (!isLogicalExpired(remote)) {
                // 未过期：回填一级后返回
                localCache.put(key, remote);
                return remote.getData();
            }
            // 3. 已逻辑过期：**先返回旧值**，再异步单飞重建（防击穿的关键一行）
            localCache.put(key, remote);
            asyncRebuild(key, nullKey, loader);
            return remote.getData();
        }

        // 4. 两级都没有：走同步加载（内部有分布式锁去重）
        return loadWithLock(key, nullKey, loader);
    }

    /**
     * 清缓存（写操作后调用；**先更新 DB 再调本方法**，见 spec §6.2 双写一致性）
     *
     * 为什么同时删一级与二级：一级缓存是本机内存，不删它的话
     * "本机读到自己刚改的数据"是对的，但"本机读到别人改的数据"仍是旧的。
     * 两级一起删是唯一简单正确的口径（延迟双删见调用方注释）。
     *
     * @param key    缓存 key
     * @param nullKey 空值哨兵 key
     */
    public void evict(String key, String nullKey) {
        localCache.invalidate(key);
        // Redis 删失败不能影响主流程：缓存删不掉只是"脏一会儿"，而抛错会让
        // 已经成功的 DB 写入对用户表现为失败（比脏缓存严重得多）
        try {
            redissonClient.getBucket(key).delete();
            redissonClient.getBucket(nullKey).delete();
        } catch (Exception e) {
            log.error("[evict][{} 删除二级缓存失败 key={}，将由 TTL 兜底]", name, key, e);
        }
    }

    // ========== 内部：二级读写 ==========

    @Nullable
    @SuppressWarnings("unchecked")
    private LogicalExpireValue<T> readRemote(String key) {
        try {
            RBucket<LogicalExpireValue<T>> bucket = redissonClient.getBucket(key);
            return bucket.get();
        } catch (Exception e) {
            // Redis 不可用：降级为"没有二级缓存"，仍然走加载路径（有 DB 兜底），不抛错
            log.error("[readRemote][{} 读二级缓存失败 key={}，降级到回源]", name, key, e);
            return null;
        }
    }

    /**
     * 写二级缓存（TTL = 基线 + 随机抖动 → 防雪崩）
     */
    private void writeRemote(String key, LogicalExpireValue<T> value) {
        long ttl = physicalTtlSeconds();
        try {
            redissonClient.<LogicalExpireValue<T>>getBucket(key).set(value, ttl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("[writeRemote][{} 写二级缓存失败 key={} ttl={}s]", name, key, ttl, e);
        }
    }

    /**
     * 物理 TTL：基线 + [0, 抖动] 的随机秒（防雪崩）
     *
     * 抖动下限取 0 而不是 -jitter/2：`expire` 传负数在部分客户端会被当成"立即删除"，
     * 而"立即删除"恰好是雪崩的极端形态。向上抖动没有这个风险。
     */
    private long physicalTtlSeconds() {
        long jitter = Math.max(0, properties.getTtlJitterSeconds());
        return properties.getTtlSeconds() + (jitter == 0 ? 0 : ThreadLocalRandom.current().nextLong(jitter + 1));
    }

    // ========== 内部：加载与重建 ==========

    /**
     * 同步加载：先用本地锁收敛本机并发，再抢分布式锁收敛跨实例并发
     *
     * 抢不到分布式锁时**短等一次二级缓存**：重建方大概率正在写，
     * 等不到再自己回源——宁可多一次 DB 查询，也不让请求 hang 在锁上。
     */
    @Nullable
    private T loadWithLock(String key, String nullKey, Function<String, T> loader) {
        Object localLock = keyLocks.computeIfAbsent(key, k -> new Object());
        synchronized (localLock) {
            // 双检：等锁期间别的线程可能已经写好
            LogicalExpireValue<T> again = readRemote(key);
            if (again != null) {
                localCache.put(key, again);
                return again.getData();
            }
            if (isNullCached(nullKey)) {
                // 空值哨兵命中：**也要回填一级缓存**（一个 data=null 的占位，逻辑过期 = 空值 TTL）
                //
                // 为什么必须回填（W5-P5 评审实测发现）：只写二级哨兵的话，第二次查询会走到
                // 1 次 Redis 往返 + 1 次 `synchronized`，与"一级缓存命中"的收益差距全没了；
                // 更糟的是**并发下 10 个线程都会各自打一次 Redis**（本地锁串行），
                // 而防穿透的收益本应是"第一次之后全在内存里"。
                localCache.put(key, new LogicalExpireValue<>(null,
                        clock.nowMillis() + TimeUnit.SECONDS.toMillis(properties.getNullValueTtlSeconds())));
                return null;
            }
            // 抢锁异常（Redis 抖动）也必须降级回源：缓存层不可用时业务要能用，
            // 否则 Redis 一次抖动就把"查物料"整体变成 500
            RLock lock = null;
            boolean locked = false;
            try {
                lock = redissonClient.getLock(lockName(key));
                locked = lock.tryLock(properties.getRebuildLockWaitMillis(),
                        TimeUnit.SECONDS.toMillis(Math.max(1, properties.getRebuildLockSeconds())),
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                // 恢复中断位：吞掉中断会让上层线程池的关闭流程永远等不到
                Thread.currentThread().interrupt();
                log.warn("[loadWithLock][{} 抢重建锁被中断 key={}，直接回源]", name, key);
            } catch (RuntimeException e) {
                log.error("[loadWithLock][{} 抢重建锁失败，降级直接回源 key={}]", name, key, e);
            }
            try {
                if (!locked) {
                    // 没抢到锁：重建方可能已写好，再读一次二级缓存；仍没有就自己回源
                    LogicalExpireValue<T> afterWait = readRemote(key);
                    if (afterWait != null) {
                        localCache.put(key, afterWait);
                        return afterWait.getData();
                    }
                    log.info("[loadWithLock][{} 未抢到重建锁，直接回源 key={}]", name, key);
                    return loadAndFill(key, nullKey, loader);
                }
                // 拿到锁后再查一次二级缓存（double check）：别的实例可能刚写完
                LogicalExpireValue<T> inLock = readRemote(key);
                if (inLock != null && !isLogicalExpired(inLock)) {
                    localCache.put(key, inLock);
                    return inLock.getData();
                }
                return loadAndFill(key, nullKey, loader);
            } finally {
                unlockQuietly(lock, locked, key);
            }
        }
    }

    /**
     * 回源加载并写入两级缓存
     *
     * ========== 读路径与写路径**必须用同一个 key 空间**（W5-P5 评审发现的一处真实不一致） ==========
     *
     * 全仓口径（`StockCacheKeys` 的 Javadoc、spec §6.2 的 Key 表）是：
     * **入参一律用 {@code key}（`pm:material:{id}`），空的判定走独立的 `nullKey`**。
     * 但本方法最初写的是 `writeNullSentinel(nullKey)` + `getBucket(key)` —— 也就是
     * "读空值读 `nullKey`、写空值写 `nullKey`"虽然自洽，**却与 `InventoryCache` 之外的调用方
     * 直觉相反**：任何人用 `materialNull(id)` 去读"这个 id 是否已知不存在"都读不到
     * （因为写的是 `pm:material:null:null:1` 这类双层前缀），运维 `SCAN` 也会看到两套口径。
     *
     * 现在统一：**空值哨兵写到入参 {@code nullKey}**（即 `pm:material:null:{id}`），
     * 非空数据写 {@code key}；两者互不影响，`DEL key` 不会误删哨兵（反之亦然）。
     *
     * ========== 空值也要进一级缓存 ==========
     *
     * 回源为 null 时同时往 Caffeine 放一个 `data=null` 的占位（逻辑过期 = 空值 TTL）：
     * 否则"不存在的 id"每次都穿透到 Redis / 抢锁，**防穿透就只剩一半**（挡了 DB，没挡 Redis 与锁）。
     */
    @Nullable
    private T loadAndFill(String key, String nullKey, Function<String, T> loader) {
        T data;
        try {
            data = loader.apply(key);
        } catch (RuntimeException e) {
            // 回源失败：不缓存、不吞异常。吞掉会把这个异常变成"物料不存在"，误导排查
            log.error("[loadAndFill][{} 回源失败 key={}]", name, key, e);
            throw e;
        }
        long now = clock.nowMillis();
        if (data == null) {
            writeNullSentinel(key, nullKey);
            localCache.put(key, new LogicalExpireValue<>(null,
                    now + TimeUnit.SECONDS.toMillis(properties.getNullValueTtlSeconds())));
            return null;
        }
        LogicalExpireValue<T> value = new LogicalExpireValue<>(data,
                now + TimeUnit.SECONDS.toMillis(properties.getLogicalTtlSeconds()));
        writeRemote(key, value);
        // 写成功后清掉可能残留的空值哨兵（"之前不存在、现在存在"的典型场景：新建后立刻查）
        deleteNullSentinelQuietly(nullKey);
        localCache.put(key, value);
        return data;
    }

    /**
     * 异步单飞重建（逻辑过期后：返回旧值 + 后台重建）
     *
     * 用 `rebuildExecutor` 而不是 `CompletableFuture.runAsync`（后者用公共 ForkJoinPool，
     * 会被其它异步任务拖慢，且压测时无法单独观察本缓存的线程行为）。
     */
    private void asyncRebuild(String key, String nullKey, Function<String, T> loader) {
        if (closed.get()) {
            return;
        }
        try {
            rebuildExecutor.execute(() -> {
                RLock lock = null;
                boolean locked = false;
                try {
                    lock = redissonClient.getLock(lockName(key));
                    // 异步重建不等待：拿不到说明别人正在重建，直接跳过（旧值还能用）
                    locked = lock.tryLock(0, TimeUnit.SECONDS.toMillis(Math.max(1, properties.getRebuildLockSeconds())),
                            TimeUnit.MILLISECONDS);
                    if (!locked) {
                        return;
                    }
                    // double check：别的实例可能刚刚重建完
                    LogicalExpireValue<T> current = readRemote(key);
                    if (current != null && !isLogicalExpired(current)) {
                        localCache.put(key, current);
                        return;
                    }
                    loadAndFill(key, nullKey, loader);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    // 异步路径的异常必须自己吞掉并打日志：没人 await 它，抛出去只会丢进线程池
                    log.error("[asyncRebuild][{} 重建失败 key={}，继续返回旧值]", name, key, e);
                } finally {
                    unlockQuietly(lock, locked, key);
                }
            });
        } catch (RejectedExecutionException e) {
            // 线程池已 shutdown 或队列满：跳过重建，旧值仍可用
            log.warn("[asyncRebuild][{} 重建任务被拒绝 key={}]", name, key);
        }
    }

    @PreDestroy
    public void destroy() {
        closed.set(true);
        rebuildExecutor.shutdown();
        try {
            if (!rebuildExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                rebuildExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            rebuildExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        keyLocks.clear();
    }

    // ========== 内部：小工具 ==========

    private boolean isLogicalExpired(LogicalExpireValue<T> value) {
        return value.getLogicalExpireAt() <= clock.nowMillis();
    }

    /**
     * Redisson 锁名：统一加 `lock:` 前缀（与 {@code StockCacheKeys} 的 key 空间区分开）
     */
    private String lockName(String key) {
        return "lock:" + key;
    }

    /**
     * 抢锁是否被中断（`tryLock` 抛 InterruptedException）与"租期"参数写反的坑：
     * `tryLock(waitTime, leaseTime, unit)` —— 第一个是**等待**，第二个是**租期**。
     * 这里显式分开传，并在注释里点出来，避免下一个人误把 3 秒当等待时间。
     *
     * ========== 必须用 `unlockAsync` 而不是 `unlock`（W5-P5 实测，最贵的一个坑） ==========
     *
     * 异步重建线程在 `finally` 里释放锁。如果写的是同步的 `lock.unlock()`，
     * 在 Redis 客户端**已关闭/正在关闭**时（单测里每个用例新建一个 Redisson 替身、
     * 生产里是优雅停机）会抛出 `RedisClientException`，而这个异常会**打断 finally 之后的
     * 所有语句**——`loadAndFill` 已完成、但"释放锁"这一步抛错后，异常被 asyncRebuild 的
     * catch 吞掉，日志看起来一切正常，**但二级缓存的新值不再被验证/回填**，
     * 表现就是"重建了却还是读到旧值"。
     * 用 `unlockAsync()`（只投递命令、不等结果）可以保证释放动作不阻塞、不抛同步异常，
     * 加一个 `.whenComplete` 只记日志——释放失败最坏结果是锁等租期到期自动释放（3 秒），
     * 不会影响任何业务语义。
     */
    private void unlockQuietly(RLock lock, boolean locked, String key) {
        if (!locked) {
            return;
        }
        try {
            lock.unlockAsync().whenComplete((ignored, ex) -> {
                if (ex != null) {
                    log.debug("[unlockQuietly][{} 异步释放重建锁失败（将由租期自动释放）key={}]", name, key);
                }
            });
        } catch (Exception e) {
            log.warn("[unlockQuietly][{} 释放重建锁失败（可能租期已到自动释放）key={}]", name, key);
        }
    }

    private boolean isNullCached(String nullKey) {
        try {
            return redissonClient.getBucket(nullKey).isExists();
        } catch (Exception e) {
            log.error("[isNullCached][{} 读空值哨兵失败 key={}]", name, nullKey, e);
            return false;
        }
    }

    /**
     * 写空值哨兵
     *
     * @param key     主 key（仅用于日志定位："哪个物料被判为空"）
     * @param nullKey 空值哨兵 key（`pm:material:null:{id}`）
     */
    private void writeNullSentinel(String key, String nullKey) {
        long ttl = Math.max(1, properties.getNullValueTtlSeconds());
        try {
            redissonClient.getBucket(nullKey).set(NULL_SENTINEL, ttl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("[writeNullSentinel][{} 写空值哨兵失败 key={} nullKey={}]", name, key, nullKey, e);
        }
    }

    private void deleteNullSentinelQuietly(String nullKey) {
        try {
            redissonClient.getBucket(nullKey).delete();
        } catch (Exception e) {
            log.error("[deleteNullSentinelQuietly][{} 删除空值哨兵失败 key={}]", name, nullKey, e);
        }
    }

    // ========== 可观测性（验收：Caffeine stats 可见） ==========

    /**
     * 一级缓存的统计快照（命中数/未命中数/命中率）
     *
     * 单测直接断言 `hitCount` 增长来证明"第二次查询命中了一级缓存"，
     * 而不是靠"耗时变短"这类不稳定的间接证据。
     *
     * @return Caffeine 统计快照
     */
    public CacheStats localStats() {
        return localCache.stats();
    }

    /**
     * 当前一级缓存条目数（排查用）
     *
     * @return 条目数
     */
    public long localSize() {
        localCache.cleanUp();
        return localCache.estimatedSize();
    }

    /**
     * 缓存名（日志/指标标签用）
     *
     * @return 缓存名
     */
    public String getName() {
        return name;
    }

    /**
     * 清空**一级**缓存（仅供单测隔离）
     *
     * 生产代码里**不要**调用它：清空本地缓存等于让全部请求同时回源 DB，是自造的雪崩。
     * 单测里必须调用它，因为同一个 Spring 上下文在多个 `@Test` 之间复用，
     * 上一个用例的本地缓存会让下一个用例的"首次查询"直接命中，从而让
     * "第二次查询 hitCount 增加 1"这类断言失去意义（永远 +0 或 +2）。
     */
    public void localClear() {
        localCache.invalidateAll();
    }

    @Getter
    public static class SystemClock implements Clock {
        @Override
        public long nowMillis() {
            return System.currentTimeMillis();
        }
    }

    /**
     * 时间源（可注入 → 逻辑过期用例不必真等 300 秒）
     */
    public interface Clock {

        /**
         * 当前时间戳（epoch millis）
         *
         * @return 毫秒时间戳
         */
        long nowMillis();

    }

}
