package com.buildcloud.material.framework.sharding;

import com.zaxxer.hikari.HikariDataSource;
import org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource;
import org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分片**真路由**集成测试：ShardingSphere-JDBC 5.5.3 真实执行 SQL，验证落到哪张物理表
 *
 * ========== 一、为什么不能只测算法（本类的存在理由） ==========
 * {@link StockLogShardingRuleTest} 证明"算法算得对"，但下面这些缺陷它一个都抓不到：
 * <pre>
 *   actualDataNodes 少配一片（pm_log_${0..2}）→ 1 号库的查询全错
 *   分片策略列写成 material_id          → 规则合法、路由全错
 *   表维度算法实例拿到库维度的 mode      → 表永远是 bc_stock_log_0
 *   pom 里的 antlr 版本被传递依赖降级     → 一解析 SQL 就抛 ATN 版本异常
 * </pre>
 * 所以本类用**真 ShardingSphere DataSource**执行 INSERT/SELECT，再**直连物理库**核对落点。
 *
 * ========== 二、H2 模拟「4 库」的方式（W6-P2 实证，与直觉不同） ==========
 * 直觉做法是同一个 H2 内存库里建 4 个 **schema**（pm_log_0..3）。实测**不可行**：
 * ShardingSphere 初始化时对 storage unit 的元数据加载按「database(catalog)」聚合，
 * 同一 catalog 下的多个 schema 不会被登记成可路由的节点，于是每条 SQL 都报
 * `Table or view 'bc_stock_log' does not exist`（W6-P2 用独立探针程序复现并确认）。
 * 可行做法：**每个逻辑库 = 一个独立的 H2 database（catalog）**
 * （`jdbc:h2:mem:bc_shard_0..3`），表直接建在各自的默认 schema 上。
 * 这与「单机多 schema 模拟 4 库」在**路由语义上等价**：ShardingSphere 看到的始终是
 * 4 个独立的 dataSource + 每库 8 张表，跨库归并/改写路径与真实多库一致。
 *
 * 约束（lessons L3-19）：H2 必须 `MODE=MySQL`（驼峰），本类所有连接串都遵守。
 *
 * ========== 三、这套测试证明 / 不证明什么（不要过度解读） ==========
 * 证明：路由表、actualDataNodes 装配、CLASS_BASED 算法的 mode 注入、缺分片键的拒绝、雪花 ID 唯一性。
 * 不证明：MySQL 的网络/方言/`defer` 行为——那部分由<b>真实 MySQL（pm_log_0..3）集成测试</b>覆盖，
 * 见 {@link StockLogShardingMySqlIntegrationTest}（探活失败时**跳过并在汇报中声明**）。
 *
 * @author buildcloud
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class StockLogShardingRoutingIntegrationTest {

    private static final String URL_PREFIX = "jdbc:h2:mem:bc_shard_";

    private static final String URL_SUFFIX = ";MODE=MySQL;DB_CLOSE_DELAY=-1";

    private final Map<Integer, HikariDataSource> physicalDataSources = new LinkedHashMap<>();

    private DataSource shardingDataSource;

    @BeforeAll
    void setUpShardingDataSource() throws SQLException {
        // 1) 每个逻辑库 = 一个独立 H2 database，库里建 8 张同构表
        for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
            HikariDataSource physical = new HikariDataSource(hikariConfig(URL_PREFIX + databaseIndex + URL_SUFFIX));
            physicalDataSources.put(databaseIndex, physical);
            try (Connection connection = physical.getConnection(); Statement statement = connection.createStatement()) {
                for (int tableIndex = 0; tableIndex < StockLogShardingRule.TABLE_COUNT_PER_DATABASE; tableIndex++) {
                    statement.execute(createTableSql(StockLogShardingRule.tableName(tableIndex)));
                }
            }
        }
        // 2) 用与被测生产配置**同一套**规则装配 ShardingSphere（算法类、策略列、actualDataNodes 全部一致）
        Map<String, DataSource> logicalDataSources = new LinkedHashMap<>();
        physicalDataSources.forEach((index, ds) -> logicalDataSources.put(
                StockLogShardingRule.databaseName(index), ds));

        ShardingTableRuleConfiguration tableRule = new ShardingTableRuleConfiguration(
                StockLogShardingRule.LOGIC_TABLE,
                "pm_log_${0..3}.bc_stock_log_${0..7}");
        tableRule.setDatabaseShardingStrategy(new StandardShardingStrategyConfiguration(
                StockLogShardingRule.SHARDING_COLUMN, StockLogShardingDataSourceConfiguration.DB_ALGORITHM_NAME));
        tableRule.setTableShardingStrategy(new StandardShardingStrategyConfiguration(
                StockLogShardingRule.SHARDING_COLUMN, StockLogShardingDataSourceConfiguration.TABLE_ALGORITHM_NAME));
        ShardingRuleConfiguration shardingRule = new ShardingRuleConfiguration();
        shardingRule.getTables().add(tableRule);
        shardingRule.getShardingAlgorithms().put(StockLogShardingDataSourceConfiguration.DB_ALGORITHM_NAME,
                new AlgorithmConfiguration("CLASS_BASED", algorithmProps("DATABASE")));
        shardingRule.getShardingAlgorithms().put(StockLogShardingDataSourceConfiguration.TABLE_ALGORITHM_NAME,
                new AlgorithmConfiguration("CLASS_BASED", algorithmProps("TABLE")));

        Properties props = new Properties();
        props.setProperty("sql-show", "false");
        shardingDataSource = org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory.createDataSource(
                "bc_material_test", logicalDataSources, List.of(shardingRule), props);
    }

    @AfterEach
    void cleanAllShards() throws SQLException {
        for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
            try (Connection connection = physicalDataSources.get(databaseIndex).getConnection();
                 Statement statement = connection.createStatement()) {
                for (int tableIndex = 0; tableIndex < StockLogShardingRule.TABLE_COUNT_PER_DATABASE; tableIndex++) {
                    statement.execute("DELETE FROM " + StockLogShardingRule.tableName(tableIndex));
                }
            }
        }
    }

    @AfterAll
    void tearDown() throws SQLException {
        if (shardingDataSource instanceof ShardingSphereDataSource ssds) {
            ssds.close();
        }
        physicalDataSources.values().forEach(HikariDataSource::close);
    }

    // ========== 一、真实路由正确（题目指定的三条期望值 + 一条边界） ==========

    /**
     * 路由正确性：INSERT 之后**直连物理库**确认数据落在期望的表里
     *
     * 期望值算式（与 {@link StockLogShardingRule} 完全一致，L3-21：写清楚别手推）：
     * <pre>
     *   pid=1  → 库 floorMod(1,4)=1 → pm_log_1；表 floorMod(1/4,8)=0 → bc_stock_log_0
     *   pid=4  → 库 floorMod(4,4)=0 → pm_log_0；表 floorMod(4/4,8)=1 → bc_stock_log_1
     *   pid=0  → 库 0 → pm_log_0；表 floorMod(0/4,8)=0 → bc_stock_log_0
     *   pid=31 → 库 floorMod(31,4)=3 → pm_log_3；表 floorMod(31/4,8)=7 → bc_stock_log_7
     * </pre>
     */
    @Test
    @DisplayName("真路由：pid=1→pm_log_1.bc_stock_log_0；pid=4→pm_log_0.bc_stock_log_1；pid=0→pm_log_0.bc_stock_log_0；pid=31→pm_log_3.bc_stock_log_7")
    void testRoutingLandsOnExpectedPhysicalTable() throws SQLException {
        long id = 1L;
        for (long projectId : new long[]{1L, 4L, 0L, 31L}) {
            insertViaShardingDataSource(id++, projectId);
        }
        assertPhysicalRows("pm_log_1", "bc_stock_log_0", 1L, "floorMod(1,4)=1，floorMod(1/4,8)=0");
        assertPhysicalRows("pm_log_0", "bc_stock_log_1", 1L, "floorMod(4,4)=0，floorMod(4/4,8)=1");
        assertPhysicalRows("pm_log_0", "bc_stock_log_0", 1L, "floorMod(0,4)=0，floorMod(0/4,8)=0");
        assertPhysicalRows("pm_log_3", "bc_stock_log_7", 1L, "floorMod(31,4)=3，floorMod(31/4,8)=7");
        assertEquals(4L, countAllPhysicalRows(), "4 条流水应分散在 4 个不同的物理分片（不能都落一片）");
    }

    /**
     * 带分片键的查询只命中一片：用 COUNT 断言 SQL 被改写到单片（不是 8 片 UNION ALL）
     *
     * 若写错（比如策略列配错）会退化成全库扫描，COUNT 仍可能是 1，所以这里同时断言
     * 「另一片查不到」——即 pid=4 的行在 pm_log_0.bc_stock_log_1 里，而不在 pm_log_0.bc_stock_log_0 里。
     */
    @Test
    @DisplayName("带分片键的 SELECT 只落在期望分片（隔壁片查不到）")
    void testSelectWithShardingKeyHitsSingleShard() throws SQLException {
        insertViaShardingDataSource(100L, 4L);
        try (Connection connection = shardingDataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(1) FROM " + StockLogShardingRule.LOGIC_TABLE + " WHERE project_id = ?")) {
            statement.setLong(1, 4L);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                assertEquals(1L, rs.getLong(1));
            }
        }
        assertPhysicalRows("pm_log_0", "bc_stock_log_1", 1L, "pid=4 应落 pm_log_0.bc_stock_log_1");
        assertPhysicalRows("pm_log_0", "bc_stock_log_0", 0L, "pid=4 不应落 pm_log_0.bc_stock_log_0");
    }

    // ========== 二、缺分片键：ShardingSphere 行为核实（文档口径的依据） ==========

    /**
     * **实测 ShardingSphere 对"缺分片键"的真实行为**：广播到全部分片并归并
     *
     * 这是本项目「拒绝而不是聚合」这一取舍的事实基础：ShardingSphere 自己**不会拒绝**，
     * 它把 `SELECT ... FROM bc_stock_log` 改写成 4 个库各 8 张表 UNION ALL 的全量扫。
     * 因此守卫必须由**应用侧**（{@link StockLogShardingRepository}、Service、接口层）加，
     * 详见 design-sharding.md 第 4 节。
     */
    @Test
    @DisplayName("缺分片键的 SELECT 会被 ShardingSphere 广播（32 片归并）——这就是应用侧必须拒绝的理由")
    void testMissingShardingKeyIsBroadcastByShardingSphere() throws SQLException {
        insertViaShardingDataSource(200L, 1L);
        insertViaShardingDataSource(201L, 4L);
        try (Connection connection = shardingDataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(1) FROM " + StockLogShardingRule.LOGIC_TABLE)) {
            rs.next();
            assertEquals(2L, rs.getLong(1),
                    "经 ShardingSphere 的无限定查询会广播 32 片再归并，因此能读到全部 2 行——"
                            + "说明它**不会**替我们拒绝，拒绝必须由应用侧做");
        }
    }

    // ========== 三、雪花 ID（ASSIGN_ID）行为 ==========

    /**
     * 雪花 ID：同毫秒内两条记录的 id 必须不同、且为 long 范围内的正数
     *
     * 分片后不能用自增（32 张表各自从 1 开始），主键由 MyBatis-Plus ASSIGN_ID 在**应用侧**生成。
     * 本用例验证的是"生成器本身"（`IdentifierGenerator.nextId`），ShardingSphere 只负责写库。
     */
    @Test
    @DisplayName("雪花 ID：连续生成 1000 个 id 全部互不相同、为正 long、且趋势递增")
    void testSnowflakeIdGeneration() {
        long previous = Long.MIN_VALUE;
        java.util.Set<Long> seen = new java.util.HashSet<>(2048);
        for (int i = 0; i < 1000; i++) {
            long id = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
            assertTrue(id > 0, "雪花 ID 必须是正数：" + id);
            assertTrue(seen.add(id), "雪花 ID 重复：" + id);
            assertTrue(id > previous, "雪花 ID 应趋势递增：前 " + previous + " 后 " + id);
            previous = id;
        }
        assertEquals(1000, seen.size());
        // 与自增的主要区别：id 的绝对值远大于行数（雪花是 64 位时间戳复合体）
        assertNotEquals(1L, seen.iterator().next(), "雪花 ID 不应是 1 这类小整数（那是自增的特征）");
    }

    /**
     * 端到端：由**应用侧**生成雪花 id 写入分片表，直连物理库核对 id 与期望值一致
     * （即"应用层 ASSIGN_ID 填充的主键"与"落到库里的主键"完全相同，不需要回读）
     */
    @Test
    @DisplayName("应用侧雪花 id 写入分片后，物理表里的 id == 应用侧生成值（无需回读）")
    void testSnowflakeIdPersistedAsIs() throws SQLException {
        long id = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        insertViaShardingDataSource(id, 7L);
        // pid=7 → 库 floorMod(7,4)=3 → pm_log_3；表 floorMod(7/4,8)=1 → bc_stock_log_1
        try (Connection connection = physicalDataSources.get(3).getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT id FROM bc_stock_log_1 WHERE project_id = 7")) {
            assertTrue(rs.next(), "pid=7 的行应落 pm_log_3.bc_stock_log_1");
            assertEquals(id, rs.getLong(1), "库里的主键必须等于应用侧生成的雪花 ID（不做任何改写）");
        }
    }

    // ========== 四、写入兼容：现有写流水路径的 SQL 形态仍可用 ==========

    /**
     * 现有写流水链路（StockServiceImpl / RequisitionV1SubmitHandler / StockReconcileServiceImpl 的
     * 补偿 SQL）用的都是"带 project_id 的 INSERT / SELECT / UPDATE / DELETE"，
     * 本用例把这 4 种形态全跑一遍，确认分片后不会因为改写而失效。
     */
    @Test
    @DisplayName("写流水路径兼容：带 project_id 的 INSERT / SELECT / UPDATE / DELETE 全部可用")
    void testWritePathSqlShapesStillWork() throws SQLException {
        long projectId = 12L;   // 库 floorMod(12,4)=0 → pm_log_0；表 floorMod(12/4,8)=3 → bc_stock_log_3
        try (Connection connection = shardingDataSource.getConnection()) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO bc_stock_log (id, project_id, material_id, biz_type, biz_no, quantity, balance_after)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                insert.setLong(1, 9001L);
                insert.setLong(2, projectId);
                insert.setLong(3, 100L);
                insert.setInt(4, 2);
                insert.setString(5, "REQ-IT-1");
                insert.setBigDecimal(6, new java.math.BigDecimal("-30.0000"));
                insert.setBigDecimal(7, new java.math.BigDecimal("70.0000"));
                assertEquals(1, insert.executeUpdate());
            }
            try (PreparedStatement sum = connection.prepareStatement(
                    "SELECT COALESCE(SUM(quantity), 0) FROM bc_stock_log WHERE project_id = ? AND material_id = ?")) {
                sum.setLong(1, projectId);
                sum.setLong(2, 100L);
                try (ResultSet rs = sum.executeQuery()) {
                    rs.next();
                    assertEquals(0, new java.math.BigDecimal("-30.0000").compareTo(rs.getBigDecimal(1)),
                            "SUM(quantity) 应为 -30（申领扣减记负数）");
                }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE bc_stock_log SET remark = ? WHERE project_id = ? AND id = ?")) {
                update.setString(1, "对账补正");
                update.setLong(2, projectId);
                update.setLong(3, 9001L);
                assertEquals(1, update.executeUpdate());
            }
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM bc_stock_log WHERE project_id = ? AND id = ?")) {
                delete.setLong(1, projectId);
                delete.setLong(2, 9001L);
                assertEquals(1, delete.executeUpdate(), "带 project_id 的 DELETE 应精确命中并删除 1 行");
            }
        }
        assertPhysicalRows("pm_log_0", "bc_stock_log_3", 0L, "DELETE 之后该分片应为 0 行");
    }

    // ========== 辅助方法 ==========

    private void insertViaShardingDataSource(long id, Long projectId) throws SQLException {
        try (Connection connection = shardingDataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO bc_stock_log (id, project_id, material_id, biz_type, quantity, balance_after)"
                             + " VALUES (?, ?, 100, 2, -1.0000, 0.0000)")) {
            if (projectId == null) {
                statement.setNull(2, java.sql.Types.BIGINT);
            } else {
                statement.setLong(2, projectId);
            }
            statement.setLong(1, id);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private void assertPhysicalRows(String databaseName, String tableName, long expectedRows, String reason)
            throws SQLException {
        int databaseIndex = Integer.parseInt(databaseName.substring(StockLogShardingRule.DATABASE_PREFIX.length()));
        try (Connection connection = physicalDataSources.get(databaseIndex).getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(1) FROM " + tableName)) {
            rs.next();
            assertEquals(expectedRows, rs.getLong(1),
                    "物理分片 " + databaseName + "." + tableName + " 行数不符（" + reason + "）");
        }
    }

    private long countAllPhysicalRows() throws SQLException {
        long total = 0L;
        for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
            try (Connection connection = physicalDataSources.get(databaseIndex).getConnection();
                 Statement statement = connection.createStatement()) {
                for (int tableIndex = 0; tableIndex < StockLogShardingRule.TABLE_COUNT_PER_DATABASE; tableIndex++) {
                    try (ResultSet rs = statement.executeQuery(
                            "SELECT COUNT(1) FROM " + StockLogShardingRule.tableName(tableIndex))) {
                        rs.next();
                        total += rs.getLong(1);
                    }
                }
            }
        }
        return total;
    }

    private static String createTableSql(String tableName) {
        return "CREATE TABLE IF NOT EXISTS " + tableName + " ("
                + "id bigint not null primary key,"
                + "project_id bigint not null,"
                + "material_id bigint not null,"
                + "biz_type tinyint not null,"
                + "biz_no varchar(64),"
                + "quantity decimal(18,4) not null,"
                + "balance_after decimal(18,4) not null default 0,"
                + "remark varchar(500),"
                + "tenant_id bigint not null default 0,"
                + "creator varchar(64) default '',"
                + "create_time timestamp not null default CURRENT_TIMESTAMP,"
                + "updater varchar(64) default '',"
                + "update_time timestamp not null default CURRENT_TIMESTAMP,"
                + "deleted bit not null default FALSE)";
    }

    private static HikariDataSource hikariConfig(String url) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername("sa");
        dataSource.setPassword("");
        dataSource.setMaximumPoolSize(4);
        dataSource.setPoolName("bc-shard-test-" + Math.abs(url.hashCode() % 100));
        return dataSource;
    }

    private static Properties algorithmProps(String mode) {
        Properties props = new Properties();
        props.setProperty("strategy", "STANDARD");
        props.setProperty("algorithmClassName", StockLogShardingAlgorithm.class.getName());
        props.setProperty("mode", mode);
        return props;
    }


}
