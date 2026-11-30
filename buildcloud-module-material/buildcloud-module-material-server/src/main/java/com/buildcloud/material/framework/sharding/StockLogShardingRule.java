package com.buildcloud.material.framework.sharding;

/**
 * 库存流水分片规则（**纯函数**，不依赖 ShardingSphere，便于单测与文档引用）
 *
 * ========== 一、拓扑 ==========
 * <pre>
 *   逻辑表 bc_stock_log
 *     → 4 个逻辑库 pm_log_0..3（D18：单机 MySQL 多 schema 模拟）
 *       × 每库 8 张表 bc_stock_log_0..7
 *     = 32 个物理分片
 * </pre>
 *
 * ========== 二、路由算法（与 spec §6.3 的"哈希取模"是同一件事） ==========
 * <pre>
 *   库序号 dbIndex  = project_id % 4                (0..3)
 *   表序号 tblIndex = (project_id / 4) % 8          (0..7)   ← 整除
 *   物理表         = pm_log_{dbIndex}.bc_stock_log_{tblIndex}
 * </pre>
 *
 * 为什么这样写才叫"哈希取模 32 片"：
 * <pre>
 *   把两段拼起来就是 `shardIndex = project_id % 32`（因为 32 = 4 × 8 且 4 | 32）：
 *     project_id % 32 = (project_id % 4) + 4 × ((project_id / 4) % 8)
 *   也就是「先对 32 取模，再把 32 个桶按 4 个一段切成库、段内偏移切成表」。
 *   所以本算法与 ShardingSphere 5 的 `MOD`（及旧版 `INLINE`）对 32 取模**完全等价**，
 *   只是显式拆成两段，好处是：
 *     1. **相邻 project_id 分散到不同库**（库 = %4），而不是先塞满 0 号库的 8 张表再进 1 号库；
 *        前者让 4 个库的写入压力天然轮转，后者会让"最近新建的一批项目"全部压在一个库上（热点库）；
 *     2. 库/表两段各自有独立的扩展语义：扩容到 8 库 × 8 表 = 64 片时，只要改「库 = %8，
 *        表 = (project_id / 8) % 8」——**分片键的模数变了但段内公式不变**，迁移面更可控。
 * </pre>
 *
 * ========== 三、为什么不用 ShardingSphere 内置的 MOD 而要自己实现（STANDARD 算法） ==========
 * 1. **缺分片键时能拒绝**：内置 MOD/INLINE 遇到分片键缺失会**广播 32 片**
 *    （SELECT 返回 32 次结果、UPDATE/DELETE 改 32 张表）。spec §6.3 明确"必须带项目条件"，
 *    本项目选择**拒绝**而不是广播（理由见 docs/architecture/design-sharding.md 第 4 节）。
 *    自定义算法可以在 `doSharding(availableTargetNames, shardingValue)` 里对"无分片键"直接抛
 *    {@link com.buildcloud.material.framework.sharding.StockLogShardingException}；
 * 2. **可测**：算法是纯函数，`dbIndex(1) == 1`、`tableIndex(4) == 1` 这类期望值能在单测里手算；
 * 3. **与库表命名解耦**：算法只产出序号，名字由 {@link #databaseName(int)} /
 *    {@link #tableName(int)} 拼装，`actualDataNodes` 的命名规则与算法共用同一套常量。
 *
 * **注意（lessons L3-21）**：序号从 0 开始且顺序就是"直觉顺序"，但 `floorMod(1, 4) == 1`
 * 意味着 `project_id = 1` 落在 **1 号库**（不是 0 号库）——写用例时不要手推归属，
 * 用本类的静态方法算期望值，注释里写出算式。
 *
 * ========== 四、负数保护 ==========
 * `project_id` 是 `bigint NOT NULL`，理论上不会为负；但分布脚本/造数工具可能灌进负数，
 * `%` 对负数返回负值（Java 与 MySQL 都是），会让序号落到 -3..-1 从而找不到分片。
 * 一律用 {@link Math#floorMod(long, int)}（对正数与 `%` 等价，对负数返回 0..n-1），
 * 与 W5 对账 Job 的 `Math.floorMod(projectId, shardTotal)` 保持同一口径。
 *
 * @author buildcloud
 */
public final class StockLogShardingRule {

    /**
     * 逻辑表名（ShardingSphere 里 SQL 写的名字；物理表是 bc_stock_log_0..7）
     */
    public static final String LOGIC_TABLE = "bc_stock_log";

    /**
     * 分片键列名（spec §6.3）
     */
    public static final String SHARDING_COLUMN = "project_id";

    /**
     * 逻辑库数量（D18：pm_log_0..3）
     */
    public static final int DATABASE_COUNT = 4;

    /**
     * 每个逻辑库里的表数量
     */
    public static final int TABLE_COUNT_PER_DATABASE = 8;

    /**
     * 总分片数 = 4 × 8 = 32
     */
    public static final int TOTAL_SHARD_COUNT = DATABASE_COUNT * TABLE_COUNT_PER_DATABASE;

    /**
     * 逻辑库名前缀，实际库名 = 前缀 + 库序号
     */
    public static final String DATABASE_PREFIX = "pm_log_";

    /**
     * 物理表名前缀，实际表名 = 前缀 + 表序号（逻辑表名 + 下划线 + 序号）
     */
    public static final String TABLE_PREFIX = LOGIC_TABLE + "_";

    /**
     * 4 个物理库名（顺序即库序号 0..3），传给分片算法做"候选节点"校验
     */
    public static final java.util.List<String> DATABASE_NAMES = buildNames(DATABASE_PREFIX, DATABASE_COUNT);

    /**
     * 8 个物理表名（顺序即表序号 0..7）
     */
    public static final java.util.List<String> TABLE_NAMES = buildNames(TABLE_PREFIX, TABLE_COUNT_PER_DATABASE);

    private StockLogShardingRule() {
    }

    private static java.util.List<String> buildNames(String prefix, int count) {
        java.util.List<String> names = new java.util.ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            names.add(prefix + index);
        }
        return java.util.List.copyOf(names);
    }

    /**
     * 计算库序号：`floorMod(projectId, 4)`
     *
     * @param projectId 项目编号（分片键）
     * @return 0..3
     */
    public static int databaseIndex(Long projectId) {
        return Math.floorMod(requireProjectId(projectId), DATABASE_COUNT);
    }

    /**
     * 计算表序号：`floorMod(projectId / 4, 8)`
     *
     * @param projectId 项目编号（分片键）
     * @return 0..7
     */
    public static int tableIndex(Long projectId) {
        return Math.floorMod(requireProjectId(projectId) / DATABASE_COUNT, TABLE_COUNT_PER_DATABASE);
    }

    /**
     * 计算"整体分片序号"：等价于 `floorMod(projectId, 32)`
     *
     * 只用于日志与造数对齐（"这条流水落在第几片"），路由本身走库/表两段。
     *
     * @param projectId 项目编号
     * @return 0..31
     */
    public static int shardIndex(Long projectId) {
        return Math.floorMod(requireProjectId(projectId), TOTAL_SHARD_COUNT);
    }

    /**
     * 库名：`pm_log_{databaseIndex}`
     *
     * @param databaseIndex 库序号 0..3
     * @return 物理库名
     */
    public static String databaseName(int databaseIndex) {
        checkRange(databaseIndex, DATABASE_COUNT, "库序号");
        return DATABASE_PREFIX + databaseIndex;
    }

    /**
     * 物理表名：`bc_stock_log_{tableIndex}`
     *
     * @param tableIndex 表序号 0..7
     * @return 物理表名
     */
    public static String tableName(int tableIndex) {
        checkRange(tableIndex, TABLE_COUNT_PER_DATABASE, "表序号");
        return TABLE_PREFIX + tableIndex;
    }

    /**
     * 某个 projectId 的完整物理位置（日志/排查/文档展示用）
     *
     * @param projectId 项目编号
     * @return 形如 `pm_log_1.bc_stock_log_1`
     */
    public static String physicalLocation(Long projectId) {
        return databaseName(databaseIndex(projectId)) + "." + tableName(tableIndex(projectId));
    }

    /**
     * 分片键非空校验
     *
     * 抽成 public static 是为了让调用方（Service 层的前置校验、健康检查接口）复用同一句错误文案，
     * 避免"算法抛出被 ShardingSphere 包装成 SQLException"之后丢失原始语义。
     *
     * @param projectId 项目编号
     * @return 原值（便于链式调用）
     * @throws StockLogShardingException projectId 为 null
     */
    public static long requireProjectId(Long projectId) {
        if (projectId == null) {
            throw new StockLogShardingException(
                    "bc_stock_log 的分片键 project_id 不能为空：该表按 project_id 分 32 片，"
                            + "缺少分片键的 SQL 会广播到全部分片，已在分片算法层拒绝");
        }
        return projectId;
    }

    private static void checkRange(int index, int count, String label) {
        if (index < 0 || index >= count) {
            throw new IllegalArgumentException(label + "越界：" + index + "（合法范围 0.." + (count - 1) + "）");
        }
    }

}
