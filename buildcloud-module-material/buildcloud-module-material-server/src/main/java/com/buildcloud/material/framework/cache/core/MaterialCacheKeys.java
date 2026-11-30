package com.buildcloud.material.framework.cache.core;

/**
 * 物料两级缓存的 Key 集中定义（spec v1.2 §6.2 缓存体系表）
 *
 * ========== 为什么单独一个类（与 {@code StockCacheKeys} 同一条纪律） ==========
 *
 * `pm:material:{id}`、`pm:material:null:{id}`、`pm:catalog:all`、`bf:material`、`lock:pm:material:{id}`
 * 这五类 key 会同时出现在：本模块代码、测试断言、运维排查手册（`SCAN pm:material:*`）、
 * 演示脚本。任何一处多写一个冒号，表现都是"缓存永远不命中"或"删了缓存还在"——
 * 是最难发现的一类缺陷。故收口到一个 final 类，只暴露方法，禁止字面量拼接。
 *
 * ========== Redis Cluster 说明 ==========
 *
 * 与 `StockCacheKeys` 一致，**不带** `{...}` hash tag：本类里的 key 都是**单 key 操作**
 * （GET/SET/DEL/锁），不参与 Lua 多 key 脚本，因此不存在 CROSSSLOT 问题。
 * 若将来把限流与缓存放进同一个脚本，需要给同一业务维度加 hash tag。
 *
 * @author buildcloud
 */
public final class MaterialCacheKeys {

    /**
     * 物料两级缓存主 key 前缀：`pm:material:{id}`
     */
    private static final String MATERIAL_PREFIX = "pm:material:";

    /**
     * 空值哨兵 key 前缀：`pm:material:null:{id}`
     *
     * 为什么**不复用主 key 写一个 NULL 值**：
     * ① 主 key 的物理 TTL 是 600s（防雪崩），空值要的是 60s，共用会让"刚删除的物料"
     *    被判为不存在长达 10 分钟；
     * ② 分开后，`DEL pm:material:{id}`（写操作清缓存的标准动作）不会误删空值哨兵，
     *    也不会因为"删了主 key 但哨兵还在"而查不到刚新建的物料——两者生命周期独立。
     */
    private static final String NULL_PREFIX = "pm:material:null:";

    /**
     * 重建锁前缀：`lock:pm:material:{id}`（Redisson RLock 的 key 会被 Redisson 再加一层前缀）
     */
    private static final String LOCK_PREFIX = "lock:pm:material:";

    /**
     * 物料目录（分类树）缓存 key：`pm:catalog:all`（spec §6.2 原文）
     */
    private static final String CATALOG_ALL = "pm:catalog:all";

    /**
     * 物料目录空值哨兵 key：`pm:catalog:all:null`
     *
     * 与物料同理：目录表为空（全新租户）是完全合法的状态，必须缓存住，
     * 否则"没有目录"这个结论每秒都要回源一次。
     */
    private static final String CATALOG_ALL_NULL = "pm:catalog:all:null";

    private MaterialCacheKeys() {
    }

    /**
     * 物料缓存 key：`pm:material:{id}`
     *
     * @param id 物料编号
     * @return Redis key
     */
    public static String material(Long id) {
        return MATERIAL_PREFIX + id;
    }

    /**
     * 物料空值哨兵 key：`pm:material:null:{id}`
     *
     * @param id 物料编号
     * @return Redis key
     */
    public static String materialNull(Long id) {
        return NULL_PREFIX + id;
    }

    /**
     * 物料重建锁 key：`lock:pm:material:{id}`
     *
     * @param id 物料编号
     * @return Redisson 锁名
     */
    public static String materialLock(Long id) {
        return LOCK_PREFIX + id;
    }

    /**
     * 物料目录缓存 key：`pm:catalog:all`
     *
     * @return Redis key
     */
    public static String catalogAll() {
        return CATALOG_ALL;
    }

    /**
     * 物料目录空值哨兵 key：`pm:catalog:all:null`
     *
     * @return Redis key
     */
    public static String catalogAllNull() {
        return CATALOG_ALL_NULL;
    }

}
