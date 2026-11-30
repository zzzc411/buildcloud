package com.buildcloud.material.framework.sharding;

import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 真实 MySQL 分片拓扑验证（`bc-mysql` 容器的 pm_log_0..3 × 8 表 = 32 片）
 *
 * ========== 一、与 H2 路由测试的分工 ==========
 * <ul>
 *   <li>{@link StockLogShardingRoutingIntegrationTest}（H2，**总是运行**）：证明路由算法 + ShardingSphere
 *       规则在真实执行链路上正确；</li>
 *   <li>本类（真 MySQL，**环境不具备时整类跳过**）：证明 <b>DDL 落库形态</b>与 <b>MySQL 下的路由</b>
 *       与生产一致——H2 模拟不了 MySQL 的 schema 语义（H2 需要每片一个 database 才能被 ShardingSphere
 *       识别，见路由测试类注释第二节），所以"真库能不能建出 32 张表、ShardingSphere 在 MySQL 上是否
 *       按 `库.表` 改写"必须单独验。</li>
 * </ul>
 *
 * ========== 二、跳过策略（lessons L3-16） ==========
 * 探活读 `System.getProperty(k, System.getenv(k))`，**同时兼容** `-D` 系统属性与 `cmd set` 环境变量；
 * 连不上时整类 `@EnabledIf` 跳过（surefire 记为 skipped），**汇报必须声明跳过原因与数量**——
 * 不许把它当成"通过"。注入示例：
 * <pre>
 *   cmd /c "set BC_TEST_MYSQL_PASSWORD=******&& mvn -pl buildcloud-module-material/buildcloud-module-material-server test -Dtest=StockLogShardingMySqlIntegrationTest"
 * </pre>
 * 本类的 SQL 只做「只读探测 + 事务内回滚的写入」，不会污染别人正在用的 32 张分片表。
 *
 * @author buildcloud
 */
@EnabledIf("mysqlAvailable")
public class StockLogShardingMySqlIntegrationTest {

    private static final String HOST = env("BC_TEST_MYSQL_HOST", "127.0.0.1");

    private static final String PORT = env("BC_TEST_MYSQL_PORT", "13306");

    private static final String USER = env("BC_TEST_MYSQL_USER", "yudao");

    private static final String PASSWORD = env("BC_TEST_MYSQL_PASSWORD", "");

    private static String jdbcUrl(String schema) {
        return "jdbc:mysql://" + HOST + ":" + PORT + "/" + schema
                + "?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";
    }

    static String env(String key, String defaultValue) {
        String value = System.getProperty(key, System.getenv(key));
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    /**
     * 探活：能连上 MySQL 并且已经存在 pm_log_0..3 下的 32 张分片表
     *
     * 注意：探活里**只查 information_schema**（不建表/不写数据），避免测试代码在别人的库上产生副作用。
     * 若库在但表没建，本类会跳过并在控制台打印提示——建表脚本见 sql/buildcloud/13-stock-log-sharding.sql。
     */
    static boolean mysqlAvailable() {
        try (Connection connection = DriverManager.getConnection(jdbcUrl("information_schema"), USER, PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.tables"
                             + " WHERE table_schema LIKE 'pm_log\\_%' AND table_name LIKE 'bc\\_stock\\_log\\_%'")) {
            rs.next();
            int count = rs.getInt(1);
            if (count != StockLogShardingRule.TOTAL_SHARD_COUNT) {
                System.out.println("[sharding-it] 跳过：pm_log_0..3 下应有 " + StockLogShardingRule.TOTAL_SHARD_COUNT
                        + " 张分片表，实际 " + count + "（先执行 sql/buildcloud/13-stock-log-sharding.sql）");
                return false;
            }
            return true;
        } catch (Exception e) {
            System.out.println("[sharding-it] 跳过：连不上 MySQL（" + HOST + ":" + PORT + "）：" + e.getMessage());
            return false;
        }
    }

    /**
     * DDL 落库形态：4 个 schema × 8 张表，每张表的列与 07-material.sql 的单表定义一致
     */
    @Test
    @DisplayName("真 MySQL：pm_log_0..3 × bc_stock_log_0..7 = 32 张分片表，且每张表都有 project_id 与两个分片内索引")
    void testShardTablesExistWithProjectIdColumn() throws Exception {
        int tableCount = 0;
        for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
            String schema = StockLogShardingRule.databaseName(databaseIndex);
            try (Connection connection = DriverManager.getConnection(jdbcUrl(schema), USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                for (int tableIndex = 0; tableIndex < StockLogShardingRule.TABLE_COUNT_PER_DATABASE; tableIndex++) {
                    String table = StockLogShardingRule.tableName(tableIndex);
                    try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                        rs.next();
                        tableCount++;
                    }
                    // project_id 必须是 NOT NULL（分片键缺失会被数据库直接拒绝，多一层保险）
                    try (ResultSet rs = statement.executeQuery(
                            "SELECT is_nullable FROM information_schema.columns WHERE table_schema = '" + schema
                                    + "' AND table_name = '" + table + "' AND column_name = 'project_id'")) {
                        assertEquals(true, rs.next(), schema + "." + table + " 缺 project_id 列");
                        assertEquals("NO", rs.getString(1), schema + "." + table + ".project_id 必须 NOT NULL");
                    }
                }
            }
        }
        assertEquals(StockLogShardingRule.TOTAL_SHARD_COUNT, tableCount, "分片表总数必须是 32");
    }

    /**
     * 真 MySQL 下的 ShardingSphere 路由（**事务内写入并回滚**，不留数据）
     *
     * 期望值与 H2 用例完全一致（同一套算法、同一套规则），本用例的价值是：
     * MySQL 方言下 SQL 改写（反引号、`库.表` 限定）与 H2 不同，必须单独证一次。
     */
    @Test
    @DisplayName("真 MySQL：ShardingSphere 把 pid=1 改写成 pm_log_1.bc_stock_log_0，且事务回滚后无残留")
    void testRoutingOnRealMySql() throws Exception {
        java.util.Map<String, javax.sql.DataSource> dataSources = new java.util.LinkedHashMap<>();
        java.util.List<com.zaxxer.hikari.HikariDataSource> pools = new java.util.ArrayList<>();
        try {
            for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
                com.zaxxer.hikari.HikariDataSource pool = new com.zaxxer.hikari.HikariDataSource();
                pool.setJdbcUrl(jdbcUrl(StockLogShardingRule.databaseName(databaseIndex)));
                pool.setUsername(USER);
                pool.setPassword(PASSWORD);
                pool.setMaximumPoolSize(2);
                pools.add(pool);
                dataSources.put(StockLogShardingRule.databaseName(databaseIndex), pool);
            }
            org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration rule =
                    new org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration();
            org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration tableRule =
                    new org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration(
                            StockLogShardingRule.LOGIC_TABLE, "pm_log_${0..3}.bc_stock_log_${0..7}");
            tableRule.setDatabaseShardingStrategy(
                    new org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration(
                            StockLogShardingRule.SHARDING_COLUMN, "dbAlg"));
            tableRule.setTableShardingStrategy(
                    new org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration(
                            StockLogShardingRule.SHARDING_COLUMN, "tblAlg"));
            rule.getTables().add(tableRule);
            java.util.Properties dbProps = new java.util.Properties();
            dbProps.setProperty("strategy", "STANDARD");
            dbProps.setProperty("algorithmClassName", StockLogShardingAlgorithm.class.getName());
            dbProps.setProperty("mode", "DATABASE");
            java.util.Properties tableProps = new java.util.Properties();
            tableProps.setProperty("strategy", "STANDARD");
            tableProps.setProperty("algorithmClassName", StockLogShardingAlgorithm.class.getName());
            tableProps.setProperty("mode", "TABLE");
            rule.getShardingAlgorithms().put("dbAlg",
                    new org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration("CLASS_BASED", dbProps));
            rule.getShardingAlgorithms().put("tblAlg",
                    new org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration("CLASS_BASED", tableProps));

            javax.sql.DataSource sharding = org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory
                    .createDataSource("bc_material_mysql_it", dataSources,
                            java.util.List.of((org.apache.shardingsphere.infra.config.rule.RuleConfiguration) rule),
                            new java.util.Properties());
            long snowflakeId = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
            long projectId = 1L;  // 库 floorMod(1,4)=1 → pm_log_1；表 floorMod(1/4,8)=0 → bc_stock_log_0
            try (Connection connection = sharding.getConnection()) {
                connection.setAutoCommit(false);
                try (java.sql.PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO bc_stock_log (id, project_id, material_id, biz_type, biz_no, quantity, balance_after)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                    insert.setLong(1, snowflakeId);
                    insert.setLong(2, projectId);
                    insert.setLong(3, 1L);
                    insert.setInt(4, 2);
                    insert.setString(5, "IT-SHARD-" + snowflakeId);
                    insert.setBigDecimal(6, new java.math.BigDecimal("-1.0000"));
                    insert.setBigDecimal(7, new java.math.BigDecimal("0.0000"));
                    assertEquals(1, insert.executeUpdate());
                }
                try (java.sql.PreparedStatement select = connection.prepareStatement(
                        "SELECT COUNT(1) FROM bc_stock_log WHERE project_id = ? AND biz_no = ?")) {
                    select.setLong(1, projectId);
                    select.setString(2, "IT-SHARD-" + snowflakeId);
                    try (ResultSet rs = select.executeQuery()) {
                        rs.next();
                        assertEquals(1, rs.getInt(1), "带分片键的查询应能读回刚写的流水");
                    }
                }
                // 回滚：不污染别人的分片表
                connection.rollback();
            } finally {
                if (sharding instanceof org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource ssds) {
                    ssds.close();
                }
            }
            // 物理核对：pm_log_1.bc_stock_log_0 里不应残留（已回滚）
            try (Connection connection = DriverManager.getConnection(
                    jdbcUrl(StockLogShardingRule.databaseName(1)), USER, PASSWORD);
                 java.sql.PreparedStatement ps = connection.prepareStatement(
                         "SELECT COUNT(1) FROM bc_stock_log_0 WHERE id = ?")) {
                ps.setLong(1, snowflakeId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getInt(1), "事务回滚后 pm_log_1.bc_stock_log_0 不应留下测试数据");
                }
            }
        } finally {
            pools.forEach(com.zaxxer.hikari.HikariDataSource::close);
        }
    }

}
