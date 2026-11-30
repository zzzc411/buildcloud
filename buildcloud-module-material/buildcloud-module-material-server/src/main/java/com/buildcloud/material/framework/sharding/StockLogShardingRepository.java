package com.buildcloud.material.framework.sharding;

import org.apache.shardingsphere.infra.datanode.DataNodeInfo;
import org.apache.shardingsphere.sharding.api.sharding.standard.PreciseShardingValue;
import org.springframework.stereotype.Component;


/**
 * 库存流水分片路由入口（**应用侧**：算分片 + 只读探测 + 主事务内写入）
 *
 * ========== 一、为什么不用 "Matcher + ShardingSphere 执行 SQL" 的常规接法 ==========
 * 常规接法是「让 ShardingSphere 数据源执行改写后的 SQL」。本项目**没有**这么做，原因（ADR-007）：
 * <pre>
 *   1. 事务边界：流水必须与 bc_material_stock 的扣减在**同一个本地事务**里同成败
 *      （spec §6.1 第 ④/⑦ 步、W4-P4 的 V1 行锁链路、W5 的补偿链路都依赖这一点）。
 *      而 ShardingSphere 数据源不在 Spring 事务管理器管辖内（基座的事务绑定的是
 *      Dynamic Datasource 的 master 连接），两条连接各自提交 = 扣了库存没写流水；
 *   2. ShardingSphere 数据源还需要额外的连接池 SPI、规则存储 SPI、权限 SPI 才能自启，
 *      与基座 Druid/Seata 的代理链叠在一起时，观测与排错成本远高于收益；
 *   3. 本表**只有一种访问形态**：按 project_id 的等值读写 + 聚合。
 *      已经在 SQL 层强制带 project_id（Mapper 的每个方法都以它为首个参数），
 *      真正需要 ShardingSphere 的"SQL 解析 + 改写"能力的场景（多条件自由拼接）并不存在。
 * </pre>
 *
 * 于是本类承担 ShardingSphere 在这条链路上的**决定部分**：
 * 用同一份算法（{@link StockLogShardingAlgorithm} 的 STANDARD 实现，经
 * {@link #routeDatabase(Long)} / {@link #routeTable(Long)} 调用）算出目标库与目标表，
 * 然后把「`pm_log_3`.`bc_stock_log_2`」这样的**全限定物理表名**交回调用方，
 * 由它在自己的主事务连接上执行 SQL。
 *
 * ========== 二、分片键守卫 ==========
 * 所有写库/查询方法的第一句都是 {@link StockLogShardingRule#requireProjectId(Long)}：
 * 分片键缺失时抛 {@link StockLogShardingException}（不是返回 null、也不是广播 32 片）。
 * 这与 spec §6.3「全局查询必须带项目条件」一致，取舍理由见 design-sharding.md 第 4 节。
 * 守卫放在**应用侧**而不是只放在 ShardingSphere 算法里，是因为本链路（见第一节）
 * 不经过 ShardingSphere 执行引擎，算法只在路由 API 里被直接调用。
 *
 * @author buildcloud
 */
@Component
public class StockLogShardingRepository {

    /**
     * 分片数据源工厂（**不持有 DataSource bean**：见 {@link StockLogShardingDataSourceFactory} 类注释）
     */
    private final StockLogShardingDataSourceFactory dataSourceFactory;

    public StockLogShardingRepository(StockLogShardingDataSourceFactory dataSourceFactory) {
        this.dataSourceFactory = dataSourceFactory;
    }

    /**
     * 分片数据源（首次使用时才构建；仓储层如将来需要经 ShardingSphere 执行 SQL 时从这里取）
     *
     * @return ShardingSphere 逻辑数据源
     */
    public javax.sql.DataSource getShardingDataSource() {
        return dataSourceFactory.getDataSource();
    }

    /**
     * 库维度算法（单个实例，无状态，线程安全：doSharding 只读字段 + 纯函数）
     */
    private final StockLogShardingAlgorithm databaseAlgorithm =
            new StockLogShardingAlgorithm(StockLogShardingAlgorithm.Mode.DATABASE);

    /**
     * 表维度算法
     */
    private final StockLogShardingAlgorithm tableAlgorithm =
            new StockLogShardingAlgorithm(StockLogShardingAlgorithm.Mode.TABLE);

    /**
     * 路由到物理库名（`pm_log_0..3`）
     *
     * @param projectId 分片键（**不可为 null**）
     * @return 物理库名
     * @throws StockLogShardingException projectId 为 null
     */
    public String routeDatabase(Long projectId) {
        long shardKey = StockLogShardingRule.requireProjectId(projectId);
        return databaseAlgorithm.doSharding(StockLogShardingRule.DATABASE_NAMES,
                preciseValue(StockLogShardingRule.SHARDING_COLUMN, shardKey));
    }

    /**
     * 路由到物理表名（`bc_stock_log_0..7`）
     *
     * @param projectId 分片键（**不可为 null**）
     * @return 物理表名
     * @throws StockLogShardingException projectId 为 null
     */
    public String routeTable(Long projectId) {
        long shardKey = StockLogShardingRule.requireProjectId(projectId);
        return tableAlgorithm.doSharding(StockLogShardingRule.TABLE_NAMES,
                preciseValue(StockLogShardingRule.SHARDING_COLUMN, shardKey));
    }

    /**
     * 路由到全限定物理表名：`` `pm_log_1`.`bc_stock_log_1` ``
     *
     * 反引号是 MySQL 标识符引用；H2 的 `MODE=MySQL` 同样接受反引号（单测直连 H2 时也走这条）。
     *
     * @param projectId 分片键
     * @return 形如 `` `pm_log_0`.`bc_stock_log_4` ``
     */
    public String routeQualifiedTable(Long projectId) {
        return "`" + routeDatabase(projectId) + "`.`" + routeTable(projectId) + "`";
    }

    /**
     * 路由结果（库 + 表 + 号），供日志/健康检查输出
     *
     * @param projectId 分片键
     * @return 路由快照
     */
    public RouteTarget route(Long projectId) {
        return new RouteTarget(projectId, StockLogShardingRule.databaseIndex(projectId),
                StockLogShardingRule.tableIndex(projectId), StockLogShardingRule.shardIndex(projectId));
    }

    /**
     * 单条路由结果
     *
     * @param projectId    分片键
     * @param databaseName 物理库名
     * @param tableName    物理表名
     * @param shardIndex   分片序号（0..31，= project_id % 32）
     */
    public record RouteTarget(Long projectId, int databaseIndex, int tableIndex, int shardIndex) {

        public String databaseName() {
            return StockLogShardingRule.databaseName(databaseIndex);
        }

        public String tableName() {
            return StockLogShardingRule.tableName(tableIndex);
        }

        public String qualifiedTable() {
            return "`" + databaseName() + "`.`" + tableName() + "`";
        }

    }

    private static PreciseShardingValue<Comparable<?>> preciseValue(String column, Long value) {
        // dataNodeInfo 只在 ShardingSphere 内部"按名字反解序号"时用到，本链路不需要，给前缀即可
        return new PreciseShardingValue<>(StockLogShardingRule.LOGIC_TABLE, column,
                new DataNodeInfo(StockLogShardingRule.TABLE_PREFIX, 1, '0'),
                value);
    }

}
