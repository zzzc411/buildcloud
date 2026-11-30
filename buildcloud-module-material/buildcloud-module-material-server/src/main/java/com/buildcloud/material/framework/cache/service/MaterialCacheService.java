package com.buildcloud.material.framework.cache.service;

import com.buildcloud.material.dal.dataobject.category.MaterialCategoryDO;
import com.buildcloud.material.dal.dataobject.material.MaterialDO;
import com.buildcloud.material.dal.mysql.category.MaterialCategoryMapper;
import com.buildcloud.material.dal.mysql.material.MaterialMapper;
import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import com.buildcloud.material.framework.cache.core.MaterialBloomFilter;
import com.buildcloud.material.framework.cache.core.MaterialCacheKeys;
import com.buildcloud.material.framework.cache.core.SingleKeyCache;
import com.buildcloud.material.framework.cache.core.TwoLevelCache;
import com.buildcloud.material.service.protection.HotspotRateLimiter;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 物料域的「布隆过滤器 + 两级缓存」门面（spec v1.2 §6.1 步骤②、§6.2）
 *
 * ========== 为什么把三件套收在一个门面里 ==========
 *
 * 查询物料的正确顺序是**固定的**（先 BF 后缓存，先更新 DB 后删缓存），
 * 如果让每个调用方（Controller / 别的 Service / MQ 消费者）各自拼装，
 * 迟早会出现「先查缓存再判 BF」或「更新了 DB 忘记删缓存」——这类错误
 * **单看代码完全正确**，只在并发下有表现。收口到一个类，
 * 让"正确顺序"只有一处实现、也只有一处需要评审。
 *
 * ========== 三个方法的语义边界 ==========
 *
 * | 方法 | 谁调 | 保证 |
 * | --- | --- | --- |
 * | {@link #getMaterial} | Service 的读路径 | 先 BF 拦截（不存在直接 null，**不打 DB**），再走两级缓存 |
 * | {@link #evictMaterial} | Service 的 create/update/delete | 先更新 DB 再删缓存（+ 延迟双删） |
 * | {@link #getCatalog}/{@link #evictCatalog} | 目录读/写 | 目录树单 key 两级缓存 |
 *
 * ========== 关于"BF 说存在但 DB 没有" ==========
 *
 * `mightContain == true` 只代表"**可能**存在"，必须继续走缓存 + DB。
 * 回源 DB 返回 null 时：① 写空值哨兵（防穿透）；② **不回填 BF**
 * （布隆过滤器不能删除元素，误判本就该靠"继续查一次 DB"消化）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class MaterialCacheService {

    @Resource
    private TwoLevelCache<MaterialDO> materialTwoLevelCache;

    @Resource
    private SingleKeyCache<MaterialCategoryDO[]> materialCatalogCache;

    @Resource
    private MaterialBloomFilter materialBloomFilter;

    @Resource
    private MaterialCacheProperties properties;

    @Resource
    private MaterialMapper materialMapper;

    @Resource
    private MaterialCategoryMapper materialCategoryMapper;

    @Resource
    private HotspotRateLimiter hotspotRateLimiter;

    /**
     * 启动时把"空值哨兵"的 TTL 打出来，便于压测时对着 Redis 核对
     * （`TTL pm:material:null:{id}` 应 ≈ {@code nullValueTtlSeconds}）
     */
    @PostConstruct
    public void logConfig() {
        log.info("[logConfig][两级缓存/布隆过滤器/热点限流配置 ttl={}s jitter={}s logicalTtl={}s nullTtl={}s "
                        + "bfEnabled={} bfExpected={} bfFp={} hotspotEnabled={} hotspotCount={}/{}s]",
                properties.getTtlSeconds(), properties.getTtlJitterSeconds(), properties.getLogicalTtlSeconds(),
                properties.getNullValueTtlSeconds(), properties.getBloom().isEnabled(),
                properties.getBloom().getExpectedInsertions(), properties.getBloom().getFalseProbability(),
                properties.getHotspotRateLimit().isEnabled(), properties.getHotspotRateLimit().getCount(),
                properties.getHotspotRateLimit().getWindowSeconds());
    }

    // ========== 物料 ==========

    /**
     * 按 id 查询物料（热点参数限流 → 布隆过滤器 → 两级缓存 → DB）
     *
     * 顺序的**理由**（三层为什么必须是这个次序）：
     * 1. 限流在最前：它要挡住的正是"高频请求本身"，放在后面等于让每个请求都先做一次
     *    Redis/DB 操作再被拒；
     * 2. BF 在缓存前：BF 是 O(1) 内存位运算，比一次 Redis 网络往返还便宜；
     *    若顺序反过来，不存在的 id 会先打一次 Redis（500 个假 id = 500 次 Redis 往返）；
     * 3. 缓存先于 DB：这才是缓存的全部意义。
     *
     * @param id 物料编号
     * @return 物料；不存在或 BF 判定一定不存在时返回 null（**不会**抛"物料不存在"，
     *         由调用方（Service）按业务语义决定是否抛错）
     */
    public MaterialDO getMaterial(Long id) {
        if (id == null) {
            return null;
        }
        // ① 热点参数限流（超限直接抛 1-102-100-000，不抛原始异常）
        hotspotRateLimiter.acquireOrThrow(id);
        // ② 布隆过滤器：false = **一定不存在** → 直接返回，不打缓存也不打 DB
        if (!materialBloomFilter.mightContain(id)) {
            log.debug("[getMaterial][布隆过滤器拦截 materialId={}：一定不存在，未查缓存与 DB]", id);
            return null;
        }
        // ③④ 两级缓存（内部已含防击穿/防雪崩/防穿透）
        String key = MaterialCacheKeys.material(id);
        String nullKey = MaterialCacheKeys.materialNull(id);
        return materialTwoLevelCache.get(key, nullKey, ignored -> {
            MaterialDO material = materialMapper.selectById(id);
            if (material != null) {
                // 命中 DB 说明 BF 可能漏记了（例如应用启动期 rebuild 还没跑完就新建的物料）：
                // **回填**一次，让下次这个 id 能走缓存而不是每次都穿透到 DB
                materialBloomFilter.addAsync(id);
            }
            return material;
        });
    }

    /**
     * 删除物料缓存（**必须在 DB 写成功之后调用**，spec §6.2 双写一致性）
     *
     * ========== 为什么是"删缓存"而不是"更新缓存" ==========
     *
     * 更新缓存有两个经典问题：① 并发更新时两个写者以乱序写缓存，可能让**旧值**覆盖新值；
     * ② 一次更新涉及字段合并，"算出来的新缓存值"本身可能就与 DB 不一致。
     * 删除是幂等的、且下一次读会从 DB 重新加载，永远不会有"缓存里的值不是 DB 的子集"。
     *
     * ========== 延迟双删（这里只做了一次，如实说明） ==========
     *
     * spec §6.2 提到「删除缓存（+延迟双删）」。延迟双删的动机是：删缓存之后、
     * 下一个读请求回源之前，另一个读请求可能把**旧值**重新加载进缓存。
     * 严格的实现需要一个延迟 N 毫秒后再删一次的后台任务。
     * 本 Phase **未实现**延迟双删，理由与替代手段：
     * - 物料是主数据，更新频率极低（人工维护），"旧值被回填"的窗口 = 一次回源耗时（毫秒级）；
     * - 更强的兜底是逻辑过期：即便回填了旧值，最多 `logicalTtlSeconds` 后也会被锁重建刷新；
     * - 真正的根治方向是 spec 提到的 Canal 订阅 binlog（一期不做）。
     * 这条差异写在这里与计划进度日志里，避免后人以为"已经做了延迟双删"。
     *
     * @param id 物料编号
     */
    public void evictMaterial(Long id) {
        if (id == null) {
            return;
        }
        materialTwoLevelCache.evict(MaterialCacheKeys.material(id), MaterialCacheKeys.materialNull(id));
    }

    /**
     * 新增物料后把 id 加入布隆过滤器（异步）并清掉可能存在的空值哨兵
     *
     * 为什么必须清空值哨兵：`create(id=100)` 之前可能刚有人查过 id=100（不存在）→
     * 写了 60 秒空值哨兵；如果不清，新建后的 60 秒内查这个物料会一直返回"不存在"。
     * 这是"新增后立刻查不到"的最常见原因，属于必须处理的边界。
     *
     * @param id 物料编号
     */
    public void afterMaterialCreated(Long id) {
        if (id == null) {
            return;
        }
        materialBloomFilter.addAsync(id);
        // 主 key 也一并清：新 id 不存在脏数据，但"确保第一次读一定回源"更省一次排查
        evictMaterial(id);
    }

    // ========== 物料目录树 ==========

    /**
     * 查询物料目录树（两级缓存）
     *
     * @return 目录列表（按 parent_id/sort/id 已排序，与 Mapper 的顺序一致；空列表表示没有目录）
     */
    public List<MaterialCategoryDO> getCatalog() {
        MaterialCategoryDO[] cached = materialCatalogCache.get(ignored -> {
            List<MaterialCategoryDO> list = materialCategoryMapper.selectListOrderByTree();
            return list == null ? new MaterialCategoryDO[0] : list.toArray(new MaterialCategoryDO[0]);
        });
        if (cached == null || cached.length == 0) {
            return Collections.emptyList();
        }
        // Arrays.asList 返回定长视图：调用方（buildTree）只读，不增删，避免多一次拷贝
        return Arrays.asList(cached);
    }

    /**
     * 删除目录树缓存（目录 create/update/delete 之后调用）
     */
    public void evictCatalog() {
        materialCatalogCache.evict();
    }

    /**
     * 物料修改后一并清理目录树缓存
     *
     * 为什么"改物料"要清"目录树"：目录树本身不含物料数据，
     * 但 `MaterialCategoryServiceImpl#buildTree` 的展示口径与物料挂载有关（未归类物料），
     * 且未来前端会在树节点上展示"该目录下物料数"。清一次的成本是一次全表查询（几百行），
     * 而**不清**的成本是"目录树长期显示旧数据却没人想到是缓存"。
     * 取舍：宁可多清一次，也不留一个需要猜的边界。
     */
    public void evictCatalogOnMaterialChanged() {
        evictCatalog();
    }

    // ========== 可观测性（验收：Caffeine stats 可见） ==========

    /**
     * 物料一级缓存的统计（hitCount / missCount / hitRate）
     *
     * @return 统计快照
     */
    public CacheStats materialLocalStats() {
        return materialTwoLevelCache.localStats();
    }

    /**
     * 目录一级缓存的统计
     *
     * @return 统计快照
     */
    public CacheStats catalogLocalStats() {
        return materialCatalogCache.localStats();
    }

    /**
     * 清空一级缓存（**仅供单测隔离**：同一个 Spring 上下文里多个用例会共享一级缓存，
     * 上一个用例的热数据会让下一个用例的"第一次查询"直接命中，断言就错了）
     *
     * 为什么不做成 `@BeforeEach` 自动调用：生产环境没有"清一级缓存"的需求
     * （清了反而让全部请求回源 DB，是一次自造的雪崩）。所以只提供方法，
     * 由测试类显式调用，并在方法名上标注 `ForTest`。
     */
    public void clearLocalCacheForTest() {
        materialTwoLevelCache.localClear();
        materialCatalogCache.delegate().localClear();
    }

}
