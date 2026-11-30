package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.lang.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 单 key 的「逻辑过期 + 分布式锁重建」缓存 —— 用于**非按 id 查询**的场景
 *
 * ========== 为什么不直接用 {@link TwoLevelCache} ==========
 *
 * {@code TwoLevelCache} 的泛型载荷假设"key 与数据一一对应、且能靠 key 回源"。
 * 物料目录树是「全量查询」：key 是常量 `pm:catalog:all`，但触发重建的是**任意一个**写操作。
 * 语义上完全一样（逻辑过期 + 空值 + 锁重建），只是回源函数由调用方传入、不接收 key，
 * 所以抽出一个更薄的口子；**两级缓存/空值/抖动的实现是同一份**（委托给 TwoLevelCache）。
 *
 * ========== 为什么目录树也要单独缓存 ==========
 *
 * spec §6.2 表里 `pm:material:{id}` / **目录树** 是同一行的两种载荷。
 * 目录树是「一次查全表 + 内存组树」（见 {@code MaterialCategoryServiceImpl#buildTree}），
 * 前端每进一次物料编辑页就会拉一次；它是**读多写极少**的典型，缓存收益最高。
 *
 * @author buildcloud
 */
@Slf4j
public class SingleKeyCache<T> {

    private final TwoLevelCache<T> delegate;

    private final String key;

    private final String nullKey;

    private final RedissonClient redissonClient;

    private final MaterialCacheProperties properties;

    public SingleKeyCache(String name, String key, String nullKey, RedissonClient redissonClient,
                         MaterialCacheProperties properties) {
        this(name, key, nullKey, redissonClient, properties, new TwoLevelCache.SystemClock());
    }

    public SingleKeyCache(String name, String key, String nullKey, RedissonClient redissonClient,
                         MaterialCacheProperties properties, TwoLevelCache.Clock clock) {
        this.delegate = new TwoLevelCache<>(name, redissonClient, properties, clock);
        this.key = key;
        this.nullKey = nullKey;
        this.redissonClient = redissonClient;
        this.properties = properties;
    }

    /**
     * 读缓存（未命中/逻辑过期时按 {@code loader} 回源）
     *
     * @param loader 回源函数（不接受 key）
     * @return 数据或 null
     */
    @Nullable
    public T get(Function<Void, T> loader) {
        return delegate.get(key, nullKey, ignored -> loader.apply(null));
    }

    /**
     * 清缓存（目录/物料写操作后调用）
     */
    public void evict() {
        delegate.evict(key, nullKey);
        // 目录树的重建锁是固定 key，写操作后**顺带**释放一次是没有意义的（锁是别人的），
        // 这里只删缓存；重建由下一个读请求自己抢锁完成。
    }

    /**
     * 一级缓存统计（与 {@link TwoLevelCache#localStats()} 同源）
     *
     * @return Caffeine 统计快照
     */
    public com.github.benmanes.caffeine.cache.stats.CacheStats localStats() {
        return delegate.localStats();
    }

    /**
     * 缓存名
     *
     * @return 缓存名
     */
    public String getName() {
        return delegate.getName();
    }

    /**
     * 供测试与运维使用的底层两级缓存（只读用）
     *
     * @return 两级缓存实例
     */
    public TwoLevelCache<T> delegate() {
        return delegate;
    }

    /**
     * 主动触发一次重建（供新增/修改后**异步刷新**用，不阻塞调用方线程）
     *
     * 与 `evict()` 的区别：`evict()` 是删除（下一次读会穿透），
     * `asyncRefresh()` 是"删除 + 后台立刻重建"（下一次读大概率直接命中新值）。
     * 目录树的记录数少、重建一次只需一次全表查询，故用后者更划算。
     *
     * @param loader 回源函数
     */
    public void asyncRefresh(Function<Void, T> loader) {
        Thread thread = new Thread(() -> {
            RLock lock = redissonClient.getLock("lock:" + key);
            boolean locked = false;
            try {
                locked = lock.tryLock(0, Math.max(1, properties.getRebuildLockSeconds()), TimeUnit.SECONDS);
                if (!locked) {
                    // 别人正在重建，本次跳过（结果同样正确）
                    return;
                }
                T value = loader.apply(null);
                // 借 delegate 的写路径：写二级 + 回填一级 + 空值处理
                delegate.get(key, nullKey, ignored -> value);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.error("[asyncRefresh][{} 重建失败 key={}]", getName(), key, e);
            } finally {
                if (locked) {
                    try {
                        lock.unlock();
                    } catch (Exception ignore) {
                        // 租期已到自动释放，属正常兜底
                    }
                }
            }
        }, "material-cache-refresh-" + getName());
        thread.setDaemon(true);
        thread.start();
    }

}
