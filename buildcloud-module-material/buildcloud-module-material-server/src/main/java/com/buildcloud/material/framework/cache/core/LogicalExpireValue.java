package com.buildcloud.material.framework.cache.core;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;

/**
 * 二级缓存（Redis）里存的值：数据 + **逻辑过期时间**
 *
 * ========== 为什么要在 value 里带一个"逻辑过期时间" ==========
 *
 * 防击穿的经典陷阱是「用物理 TTL 做失效判定」：
 * key 一旦被 Redis 物理删掉，**所有**并发线程同时发现"没有了"，一起去抢锁/回源，
 * 这就是"缓存击穿"。逻辑过期的做法是：
 *
 * 1. 物理 TTL 设得比逻辑过期**长得多**（600s vs 300s）——逻辑过期后 value **仍然在 Redis 里**；
 * 2. 命中后检查 {@link #logicalExpireAt}：未过期 → 直接返回；已过期 → 返回**这份旧值**，
 *    同时只让**抢到锁的那一个线程**去回源重建，其余线程继续拿旧值。
 *
 * 于是"过期瞬间"没有任何线程在等 DB：要么拿旧值、要么去重建，不会出现 N 个线程同时回源。
 * 代价是**短时间内可能返回旧数据**（最多等一次重建的耗时），而物料是主数据
 * （名称/规格/单位），秒级旧值对业务无影响；写操作会主动删缓存，见 Service 的 update/delete。
 *
 * ========== 为什么实现 Serializable ==========
 *
 * Redisson 默认 codec 是 `JsonJacksonCodec` 之外的具体配置取决于基座 starter，
 * 但**统一走 JSON 序列化**（字段名稳定）比依赖 Java 原生序列化的 `serialVersionUID`
 * 更耐演进：加一个字段不会让老缓存全部反序列化失败。`Serializable` 只是兼容
 * 万一有地方用 JDK codec 的场景，不强依赖。
 *
 * @param <T> 载荷类型
 * @author buildcloud
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class LogicalExpireValue<T> implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 真实数据（null 表示"这个 id 确实不存在"——但空值走独立哨兵 key，不落到这里）
     */
    private T data;

    /**
     * 逻辑过期时间戳（epoch millis）；到期后由锁重建方刷新
     *
     * ========== 为什么单测里"重建后仍读到旧值"（W5-P5 实测） ==========
     *
     * 这个值是**远端时钟**写下的（Redis 里反序列化出来），而判断是否过期用的是**本机时钟**
     * （{@link TwoLevelCache.Clock}）。单测用可控时钟把"本机时间"拨到 T0+301s，
     * 但重建时写新值用的是 `clock.nowMillis() + logicalTtl` —— 也在 T0+301s 上，
     * 于是新值的过期时刻 = T0+301s+300s，本机读它当然没过期。**实现是对的**。
     *
     * 真正的坑在**跨机器时钟漂移**：若某台机器时钟快 5 分钟，它写下的 `logicalExpireAt`
     * 会比真实时间"晚 5 分钟"，其它机器会**一直认为它没过期**（缓存永远不刷新）；
     * 反之时钟慢的机器写下的值会被立刻判过期（缓存永远在重建）。
     * 生产环境必须保证 NTP 同步（本机开发环境天然同步，故不在代码里加补偿——加补偿反而
     * 会把"时钟漂移"这个运维问题掩盖成"偶发的缓存不刷新"）。
     */
    private long logicalExpireAt;

}
