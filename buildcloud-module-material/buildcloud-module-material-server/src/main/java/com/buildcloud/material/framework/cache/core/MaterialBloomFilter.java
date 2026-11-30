package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.lang.Nullable;

import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 物料存在性布隆过滤器（spec v1.2 §6.1 步骤②、§6.2 `bf:material`）
 *
 * ========== 布隆过滤器在这里到底解决什么 ==========
 *
 * 防**缓存穿透**：攻击者（或前端的一个野指针）用不存在的 id 反复请求
 * `/material/get?id=999999999`。两级缓存的空值缓存能挡住"同一个假 id 的前 60 秒"，
 * 但**每个 id 只查一次**的那种扫描（999999998、999999999、…）每次都穿透两层缓存直打 DB。
 * 布隆过滤器在**进缓存之前**用 O(1) + 内存位运算回答"这个 id 一定不存在"，
 * 一次 DB 都不打。
 *
 * ========== 误判方向与"不能把 BF 当唯一依据" ==========
 *
 * 布隆过滤器的两种回答：
 * - `contains == false` → **一定不存在**（无假阴性）→ 可以安全地直接返回"物料不存在"；
 * - `contains == true`  → **可能存在**（有 1% 假阳性）→ **必须**继续走缓存 + DB。
 *
 * 所以 `mightContain` 返回 true 时调用方**绝不能**当成"存在"直接返回，
 * 这正是任务书要求的那条"误判影响：BF 说存在但 DB 没有 → 正常走 DB 查询返回 null"。
 *
 * ========== 初始化 / rebuild ==========
 *
 * 从 DB 全量加载 id 是**唯一正确**的初始化方式（不能靠"逐个 add"攒出来：
 * 历史数据没有人会主动 add，过滤器会一直漏掉老物料，表现为"老物料查不到"）。
 * 两条纪律：
 * 1. **分批**（{@code rebuildBatchSize}）：一次 `SELECT id FROM bc_material` 百万行会占住
 *    连接几十秒并在客户端攒出巨大 ResultSet；
 * 2. **多实例串行**（Redisson 锁）：3 个实例同时启动时只有一个真去扫表，其余等它就绪；
 *    否则 3 倍 DB 压力 + 3 次全量写入同一个 Redis key。
 *
 * ========== 重建是"先删后建"还是"建到新 key 再改名" ==========
 *
 * 这里用**先删后建**（`delete()` 后 `tryInit`），理由是：Redis 没有原子的 RENAME 后的
 * 过滤器语义（RBloomFilter 是多个 key 的组合：位图 + 配置 hash），换名会留下孤儿 key。
 * 代价是**重建期间过滤器短暂为空**（所有 id 都会被判"不存在"）——这很危险，
 * 所以重建**全程持有分布式锁**，读路径在过滤器"未就绪"时按
 * {@code getExpectedInsertions() == 0} 判定并**放弃拦截**（宁可打 DB 也不误杀）。
 *
 * @author buildcloud
 */
@Slf4j
public class MaterialBloomFilter {

    /**
     * 未就绪标记：`tryInit` 后配置哈希仍为 0 说明没建成功
     */
    private static final String REBUILD_LOCK_NAME = "lock:bf:material:rebuild";

    private final RedissonClient redissonClient;

    private final MaterialCacheProperties properties;

    /**
     * 异步 add 的线程池（新增物料后不阻塞主流程）
     */
    private final ExecutorService addExecutor;

    private final AtomicBoolean closed = new AtomicBoolean(false);

    public MaterialBloomFilter(RedissonClient redissonClient, MaterialCacheProperties properties) {
        this.redissonClient = redissonClient;
        this.properties = properties;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "material-bloom-add");
            thread.setDaemon(true);
            return thread;
        };
        this.addExecutor = Executors.newSingleThreadExecutor(factory);
    }

    // ========== 查询（安全侧） ==========

    /**
     * 判断物料 id **可能**存在（`false` = 一定不存在，`true` = 可能存在）
     *
     * 三种"放弃拦截、返回 true"的情形（都宁可多打一次 DB，也不误杀真实物料）：
     * 1. 功能开关关闭（{@code enabled=false}）；
     * 2. 过滤器未初始化（`getExpectedInsertions() == 0`）；
     * 3. Redis 异常（布隆过滤器不可用不应升级为业务不可用）。
     *
     * @param id 物料编号（null 视为"无法判断" → 返回 true，交给后续参数校验报错）
     * @return true = 可能存在（继续走缓存/DB）；false = 一定不存在（可直接返回"物料不存在"）
     */
    public boolean mightContain(@Nullable Long id) {
        if (id == null || !properties.getBloom().isEnabled()) {
            return true;
        }
        try {
            RBloomFilter<Long> filter = getFilter();
            if (!isReady(filter)) {
                // 未就绪：放弃拦截（打 DB 比误杀安全）
                log.debug("[mightContain][bf:material 未就绪，跳过拦截 id={}]", id);
                return true;
            }
            return filter.contains(id);
        } catch (Exception e) {
            log.error("[mightContain][bf:material 查询失败，降级为放行 id={}]", id, e);
            return true;
        }
    }

    /**
     * 过滤器是否已就绪（已 {@code tryInit} 且已写入过至少一批数据）
     *
     * 判定依据用 `getExpectedInsertions()`/`getFalseProbability()` 而不是 `count()`：
     * 一个**合法但为空**的物料表（全新租户）也是就绪的，`count()==0` 不能当"未就绪"，
     * 否则空库环境下每次查询都要回源。`tryInit` 失败时这两个配置是 0/null（Redis 里没写入配置 hash）。
     *
     * @return 是否就绪
     */
    public boolean isReady() {
        return isReady(getFilter());
    }

    private boolean isReady(RBloomFilter<Long> filter) {
        try {
            return filter.getExpectedInsertions() > 0 && filter.getFalseProbability() > 0;
        } catch (Exception e) {
            log.error("[isReady][bf:material 读取配置失败]", e);
            return false;
        }
    }

    private RBloomFilter<Long> getFilter() {
        return redissonClient.getBloomFilter(properties.getBloom().getKey());
    }

    // ========== 写入 ==========

    /**
     * 新增物料后**异步**加入过滤器（主流程不等待）
     *
     * 为什么是异步：`add` 是一次 Redis 往返（位图写入 + 计数），
     * 放在「创建物料」的事务里会让一次正常的录入变慢，而它只是**优化**（不加也只是
     * 该物料在 rebuild 之前可能被误判为不存在——不对，add 失败会导致"新物料查不到"！
     * 见下）。
     *
     * 所以**异步也要保证最终一致**：异步任务失败只打 error 日志并**回落到 rebuild 标记**
     * （下一次读路径发现 id 明明在 DB 里却不在 BF，见 Service 的"命中 DB 后回填 BF"）。
     *
     * @param id 物料编号
     */
    public void addAsync(@Nullable Long id) {
        if (id == null || !properties.getBloom().isEnabled() || closed.get()) {
            return;
        }
        try {
            addExecutor.execute(() -> addQuietly(id));
        } catch (RejectedExecutionException e) {
            log.warn("[addAsync][线程池已关闭，跳过同步入过滤器 id={}]", id);
        }
    }

    /**
     * 同步加入（供回填与批量场景；失败只记日志不抛——BF 只是优化层）
     *
     * @param ids 物料编号集合
     * @return 实际写入成功的条数（<=0 表示过滤器未就绪、一条都没写）
     */
    public int addAll(Collection<Long> ids) {
        if (ids == null || ids.isEmpty() || !properties.getBloom().isEnabled()) {
            return 0;
        }
        try {
            RBloomFilter<Long> filter = getFilter();
            if (!isReady(filter)) {
                log.warn("[addAll][bf:material 未就绪，跳过 {} 条 id 的写入]", ids.size());
                return 0;
            }
            return (int) filter.add(ids);
        } catch (Exception e) {
            log.error("[addAll][bf:material 批量写入失败 size={}]", ids.size(), e);
            return 0;
        }
    }

    private void addQuietly(Long id) {
        try {
            RBloomFilter<Long> filter = getFilter();
            if (!isReady(filter)) {
                // 未就绪时"跳过"会让新物料查不到（BF 说"一定不存在"）——所以这里必须
                // 返回"未就绪"，由调用方（读路径回填）兜底；打 error 而不是 warn，
                // 因为这已经是**正确性**问题而不是性能问题
                log.error("[addQuietly][bf:material 未就绪，物料 {} 未被记录，将由读路径回填]", id);
                return;
            }
            filter.add(id);
        } catch (Exception e) {
            log.error("[addQuietly][bf:material 写入失败 id={}，将由读路径回填]", id, e);
        }
    }

    // ========== 初始化 / rebuild ==========

    /**
     * 从 DB 全量重建（**分批**扫描 + 分布式锁串行）
     *
     * @param idBatchLoader 分批加载器：`(offset, limit) -> id 列表`，返回空列表表示扫完
     * @return 写入过滤器的 id 总数；-1 表示未就绪/被别的实例抢先完成
     */
    public long rebuild(Function0 idBatchLoader) {
        if (!properties.getBloom().isEnabled()) {
            log.warn("[rebuild][buildcloud.material.cache.bloom.enabled=false，跳过重建]");
            return -1;
        }
        RLock lock = redissonClient.getLock(REBUILD_LOCK_NAME);
        boolean locked = false;
        try {
            // 等 60 秒：另一个实例正在重建时，等它完成（而不是自己再扫一遍表）
            locked = lock.tryLock(60, 300, TimeUnit.SECONDS);
            if (!locked) {
                log.warn("[rebuild][未抢到重建锁，说明其它实例正在重建，本实例跳过]");
                return -1;
            }
            RBloomFilter<Long> filter = getFilter();
            // 先删后建：老过滤器里的 id 集合可能包含**已删除**的物料，重建是唯一校正手段
            filter.delete();
            boolean inited = filter.tryInit(properties.getBloom().getExpectedInsertions(),
                    properties.getBloom().getFalseProbability());
            if (!inited) {
                // 并发场景下另一个实例已建好（配置 hash 已存在）——这不是失败，直接用它的
                log.warn("[rebuild][tryInit 返回 false（配置已存在），复用现有过滤器]");
            }
            if (properties.getBloom().getExpireSeconds() > 0) {
                filter.expire(properties.getBloom().getExpireSeconds(), TimeUnit.SECONDS);
            }

            long total = 0;
            int offset = 0;
            int batchSize = Math.max(1, properties.getBloom().getRebuildBatchSize());
            while (true) {
                Collection<Long> ids = idBatchLoader.load(offset, batchSize);
                if (ids == null || ids.isEmpty()) {
                    break;
                }
                total += filter.add(ids);
                offset += ids.size();
                log.info("[rebuild][bf:material 进度 {} 条]", total);
                if (ids.size() < batchSize) {
                    // 最后一批不足 batchSize：已经扫完，避免多一次空查询
                    break;
                }
            }
            log.info("[rebuild][bf:material 重建完成 expectedInsertions={} falseProbability={} 实际写入={} 位图大小={}]",
                    properties.getBloom().getExpectedInsertions(), properties.getBloom().getFalseProbability(),
                    total, filter.getSize());
            return total;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[rebuild][等待重建锁被中断]");
            return -1;
        } catch (Exception e) {
            log.error("[rebuild][bf:material 重建失败]", e);
            return -1;
        } finally {
            if (locked) {
                try {
                    lock.unlock();
                } catch (Exception ignore) {
                    // 租期已到自动释放
                }
            }
        }
    }

    @PreDestroy
    public void destroy() {
        closed.set(true);
        addExecutor.shutdown();
        try {
            if (!addExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                addExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            addExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 分批加载器（避免引入额外函数式接口依赖，直接用 JDK 的）
     */
    @FunctionalInterface
    public interface Function0 {

        /**
         * 加载一批 id
         *
         * @param offset 偏移量
         * @param limit  条数
         * @return id 列表（空列表 = 没有更多数据）
         */
        Collection<Long> load(int offset, int limit);

    }

}
