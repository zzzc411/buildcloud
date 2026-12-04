package com.buildcloud.material.framework.cache.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

/**
 * 物料两级缓存 + 布隆过滤器 + 热点限流的配置（`buildcloud.material.cache.*`）
 *
 * ========== 为什么与 {@code ReconcileProperties} 同款写法 ==========
 *
 * 1. `@Component + @ConfigurationProperties`：本类在 `com.buildcloud.material` 之下，
 *    启动类已扫到，不必改启动类（避免动别人的入口）；
 * 2. 不用散落的 `@Value`：这里的参数是**压测期会被反复调**的（
 *    "防击穿等锁多久"、"BF 预计数量"、"限流 QPS"），集中一处才便于接 Nacos 动态刷新。
 *
 * ========== 两级缓存三张防护网对应的字段（spec v1.2 §6.2） ==========
 *
 * | 问题 | 手段 | 字段 |
 * | --- | --- | --- |
 * | 雪崩（大量 key 同时过期） | TTL 基线 + 随机抖动 | {@link #ttlSeconds} / {@link #ttlJitterSeconds} |
 * | 击穿（热点 key 过期瞬间并发回源） | 逻辑过期 + 分布式锁重建 | {@link #logicalTtlSeconds} / {@link #rebuildLockSeconds} |
 * | 穿透（查不存在的 id 反复打 DB） | 空值缓存 + 布隆过滤器 | {@link #nullValueTtlSeconds} / {@link #bloom.*} |
 *
 * @author buildcloud
 *
 * ========== Phase 3 动态刷新说明（plan-sp-resilience） ==========
 *
 * 本类已加 {@code @RefreshScope}：material-server 引入了
 * {@code spring-cloud-starter-alibaba-nacos-config} 且 application.yaml 已
 * {@code spring.config.import: optional:nacos:${spring.application.name}-...yaml}，
 * Nacos 上该 dataId 里的 {@code buildcloud.material.cache.*} 变更 →
 * RefreshEvent → 本 bean 销毁重建 → 下一次读取即拿新值（改配置不重启）。
 *
 * **已知边界（不隐藏）**：{@code @RefreshScope} 是「bean 重建」而非「字段原地改」：
 * 1. **持有本 bean 引用的单例**（如 {@code TwoLevelCache} 构造器里已把
 *    {@code localMaxSize} 读进 Caffeine {@code maximumSize}、重建线程池固定 4 线程、
 *    Lua 脚本缓存的 count/window）拿到的是**旧实例**——这些在构造期固化的值
 *    （见 {@code TwoLevelCache#TwoLevelCache}）刷新后不生效，需重启；
 * 2. **每次调用时才读字段**的路径（{@code HotspotRateLimiter#acquireOrThrow} 的
 *    enabled/count/windowSeconds、{@code TwoLevelCache} 运行期的 TTL/空值 TTL），
 *    因为 Spring 注入的是 RefreshScope 代理，调用时穿透代理取新实例 → **即时生效**。
 * 逐项「能否热更新」见 {@code docs/ops/thresholds.md}。
 */
@Component
@ConfigurationProperties(prefix = "buildcloud.material.cache")
@RefreshScope
@Data
public class MaterialCacheProperties {

    // ========== 一级缓存（Caffeine） ==========

    /**
     * 一级缓存最大条目数
     *
     * 为什么给 10000：物料是主数据（本项目量级几千条），10000 足以全量常驻；
     * 上限的作用是**兜底内存**（防止某个录入 bug 灌进来几十万条 key 把堆吃光），
     * 而不是用来做淘汰策略——淘汰靠 TTL。
     */
    private int localMaxSize = 10_000;

    /**
     * 二级缓存（Redis）物理 TTL 基线，秒
     *
     * 物理 TTL 必须**明显长于**逻辑过期时间：逻辑过期到期后由锁重建方刷新 value，
     * 如果物理 TTL 与逻辑过期一致，那么"刚判定逻辑过期"的同一时刻 key 也从 Redis 消失了，
     * 重建期间所有线程都读不到值、全部等锁——防击穿退化成"串行化"，吞吐塌陷。
     * 默认 300s 逻辑 / 600s 物理（物理 = 2 倍逻辑）。
     */
    private long ttlSeconds = 600;

    /**
     * TTL 随机抖动上限，秒（**防雪崩**）
     *
     * 实际物理 TTL = {@code ttlSeconds + random(0, ttlJitterSeconds]}。
     * 没有抖动时，一批同批写入的 key（比如夜间预热/批量导入）会在同一秒集体过期，
     * 那一秒的请求全部打到 DB——这就是雪崩。60 秒把 600s 的过期点摊成 60 个 1 秒桶，
     * 单秒峰值降到 1/60。
     *
     * spec §6.2 原文举例写的是「300s ± 60s」（基线+抖动），本类默认取 600s+[0,60]s：
     * 语义相同（都叫"带抖动"），数值差异的理由是物料是**读多写极少**的主数据，
     * 逻辑过期后多留一会儿不会给出过期太久的脏数据（写操作会主动删缓存，见 Service）。
     */
    private int ttlJitterSeconds = 60;

    /**
     * 一级缓存逻辑过期时间，秒（**防击穿**）
     *
     * 一级（Caffeine）**不设物理 TTL**，只存「逻辑过期时间戳」：到期后**不立即失效**，
     * 而是返回旧值 + 异步重建。这样热点 key 到期瞬间不会出现"所有线程同时失手"，
     * 与二级缓存同一套「逻辑过期 + 单飞重建」语义，两层行为一致，压测口径才可比。
     */
    private long logicalTtlSeconds = 300;

    /**
     * 空值缓存时间，秒（**防穿透**）
     *
     * 查不存在的 id 时不写"不存在"进二级缓存主 key（那会把 Redis 撑爆：随机 id 攻击
     * 每个都落一条），而是写一个 `NULL` 哨兵值，TTL 取短的 60s，
     * 让"某个 id 刚刚才被删"这类误判最多持续 60 秒。
     */
    private long nullValueTtlSeconds = 60;

    /**
     * 重建锁的租期，秒
     *
     * 抢不到锁的线程最多等这么久就**用旧值兜底**（而不是一直阻塞）。
     * 取 3 秒：一次物料单行查询在毫秒级，3 秒已是 2~3 个数量级的余量；
     * 再长只会把"锁持有者卡住"放大成"所有线程卡住"。
     */
    private long rebuildLockSeconds = 3;

    /**
     * 重建锁的等待时间，毫秒
     *
     * 与 {@link #rebuildLockSeconds} 是两个概念：这个是**抢锁**最多等多久（tryLock 的 waitTime），
     * 上面那个是**锁的租期**（leaseTime，防止持锁线程崩了锁永不释放）。
     */
    private long rebuildLockWaitMillis = 500;

    // ========== 布隆过滤器 ==========

    private Bloom bloom = new Bloom();

    /**
     * 布隆过滤器配置
     */
    @Data
    public static class Bloom {

        /**
         * 是否启用布隆过滤器（**总闸**）
         *
         * false 时查询路径完全跳过 BF，退化成"纯两级缓存"。
         * 用于：BF 初始化耗时（大表 rebuild 要几十秒）与启动时间的权衡场景，
         * 以及排查"是不是 BF 误判导致查不到物料"——关掉它就能立刻区分是 BF 问题还是缓存问题。
         */
        private boolean enabled = true;

        /**
         * 过滤器在 Redis 里的 key（spec §6.2 原文：`bf:material`）
         */
        private String key = "bf:material";

        /**
         * 预计插入数量（决定 bit 数组大小）
         *
         * **这个值只影响精度与内存，不影响正确性**（误判只是"多回源一次 DB"）。
         * 取大了浪费内存（1e7 条 @1% ≈ 12MB），取小了实际误判率会高于配置值。
         * 默认 100 万：物料主数据的 1000 倍余量，12MB 级别，可忽略。
         */
        private long expectedInsertions = 1_000_000L;

        /**
         * 误判率（spec §6.2 原文：1%）
         *
         * 注意这是**上界**，实际值通常更优；且误判方向**只会**是"说不存在→可能不存在"的
         * 安全侧（见 {@code MaterialBloomFilter#mightContain}），不会把真实存在的物料判死。
         */
        private double falseProbability = 0.01D;

        /**
         * 是否在启动时从 DB 全量重建
         *
         * 默认 true（布隆过滤器必须与 DB 对齐才有意义）。
         * 多实例同时启动时靠 Redisson 分布式锁串行化，只有一个节点真去扫表（见重建实现）。
         */
        private boolean rebuildOnStartup = true;

        /**
         * 重建时每批扫描的条数
         *
         * 分批的核心目的不是"省内存"（只 select id，几十万 Long 也就几 MB），
         * 而是**让每次 DB 查询可控**：一次 `SELECT id FROM bc_material` 百万行会占住
         * 一个连接几十秒，并让 MyBatis 在客户端攒出巨大 ResultSet。
         */
        private int rebuildBatchSize = 1000;

        /**
         * 过滤器过期时间，秒（0 = 永不过期）
         *
         * 默认 0：BF 由启动重建与新增 add 维护，到期自动删除反而制造一个"空的过滤器"
         * （所有物料都"不存在"），那是灾难性的。留这个开关是为了给运维一个
         * "强制下次启动重建"的手段（手动 `DEL bf:material` 也可以）。
         */
        private long expireSeconds = 0L;

    }

    // ========== 热点参数限流 ==========

    private HotspotRateLimit hotspotRateLimit = new HotspotRateLimit();

    /**
     * 热点参数（materialId）限流配置
     *
     * 与基座 `@RateLimiter`（接口级，全局限流）**互补**：接口级挡住"一个人刷接口"，
     * 这里挡"一个物料被所有请求同时打"——后者在接口级限流看来完全合法
     * （每个用户每分钟 1 次，1000 个用户同时抢同一个物料）。
     */
    @Data
    public static class HotspotRateLimit {

        /**
         * 是否启用（总闸）
         */
        private boolean enabled = true;

        /**
         * 窗口内允许的请求数
         */
        private int count = 100;

        /**
         * 窗口长度，秒
         *
         * 用**固定窗口**（Redis INCR + EXPIRE，Lua 原子）而不是滑动窗口/令牌桶：
         * 热点限流是"保护 DB 与 Redis 单 key"的粗粒度闸门，允许的误差是边界处的
         * 最多 2 倍突发（1 秒窗口的首尾各打满一次），这是可接受的成本；
         * 而滑动窗口要么多存一份 key、要么多一次 Lua 的时间比较，没有收益。
         */
        private int windowSeconds = 1;

        /**
         * 被限流时是否打 INFO 日志（压测期关掉，避免日志盘写满）
         */
        private boolean logReject = true;

    }

}
