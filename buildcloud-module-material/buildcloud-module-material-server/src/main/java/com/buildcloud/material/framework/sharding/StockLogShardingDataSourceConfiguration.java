package com.buildcloud.material.framework.sharding;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory;
import org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration;
import org.apache.shardingsphere.infra.config.rule.RuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 库存流水分库分表数据源配置（spec §6.3 / D18）
 *
 * ========== 一、这个配置**不接管** Spring 的主数据源（最重要的设计决定） ==========
 * 基座 {@code spring.datasource.dynamic}（Dynamic Datasource 4.6 + Druid + Seata AT）承担了
 * 其余 6 张业务表、多租户、@DS、单测 H2 等全部能力。如果照 ShardingSphere 的标准接法
 * 把 `spring.datasource.url` 换成 sharding-jdbc 驱动，会一次性丢掉：
 * <pre>
 *   Seata AT 的 DataSourceProxy（seata.enable-auto-data-source-proxy 与 dynamic.seata 都失效）
 *   Druid 监控与慢 SQL
 *   @DS(slave) 读写分离入口
 *   单测里 H2 的 DataSource 装配
 * </pre>
 * 所以这里**只创建一个独立的 {@link DataSource} 对象**（ShardingSphere 的
 * {@code ShardingSphereDataSource}），然后用两段式的方式把它送给
 * {@link StockLogShardingRepository}：由 Repository 把"SQL + projectId"交给"主事务连接"
 * （保证流水与库存行在同一本地事务里）。
 *
 * ========== 二、为什么是"两段式路由"而不是让 ShardingSphere 直接执行 SQL ==========
 * 直接让 ShardingSphere 执行会在"事务"上破功：数据源不参与 Spring 事务，
 * 每条 CUD 各自提交，申领扣减的「库存行 + 流水行」就不再同成败。取舍细节见
 * {@link StockLogShardedTransactionExecutor}；决策记录见 ADR-007「为什么没让
 * ShardingSphere 接管主数据源」。
 *
 * ========== 三、规则配置（等同于 YAML 的 rules: - !SHARDING） ==========
 * <pre>
 *   logicTable: bc_stock_log
 *   actualDataNodes: pm_log_${0..3}.bc_stock_log_${0..7}
 *   databaseStrategy:
 *     standard: shardingColumn = project_id, shardingAlgorithmName = bc_stock_log_db
 *   tableStrategy:
 *     standard: shardingColumn = project_id, shardingAlgorithmName = bc_stock_log_tbl
 *   keyGenerator: 无（主键由 MyBatis-Plus ASSIGN_ID 雪花算法在**应用侧**生成，
 *                 ShardingSphere 的雪花 keyGenerator 会把主键生成下沉到中间件，
 *                 与我们"业务代码里 DO.id 就已是最终值"的现状不一致，反而要多一层回读）
 * </pre>
 * 选择 STANDARD（而非 5.0 的 INLINE）的理由写在 {@link StockLogShardingAlgorithm} 类注释第二节。
 *
 * @author buildcloud
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(StockLogShardingProperties.class)
@ConditionalOnProperty(prefix = "buildcloud.material.sharding", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StockLogShardingDataSourceConfiguration {

    /**
     * 库维度算法名（规则配置里被引用；与表维度算法名分开，避免 ShardingSphere 的实例复用歧义）
     */
    public static final String DB_ALGORITHM_NAME = "bc_stock_log_project_id_db";

    /**
     * 表维度算法名
     */
    public static final String TABLE_ALGORITHM_NAME = "bc_stock_log_project_id_table";

    /**
     * 分片键列名
     */
    public static final String SHARDING_COLUMN = "project_id";

    /**
     * 创建 ShardingSphere 数据源（只在分片开关打开时创建）
     *
     * Bean 名固定为 {@code stockLogShardingDataSource}，Service 层按类型注入
     * （容器里只有一个 {@code DataSource} 类型会被 {@link StockLogShardingRepository} 特意限定，
     * 见该类的 @Qualifier）。
     *
     * @param properties `buildcloud.material.sharding.*`
     * @return ShardingSphere 逻辑数据源（SQL 写 bc_stock_log，物理落到 32 片）
     * @throws SQLException 分片数据源构建失败（配置漂移/数据源不可达）
     */
    @Bean(name = "stockLogShardingDataSource", destroyMethod = "close")
    @ConditionalOnMissingBean(name = "stockLogShardingDataSource")
    public DataSource stockLogShardingDataSource(StockLogShardingProperties properties) throws SQLException {
        validate(properties);
        Map<String, DataSource> dataSources = new LinkedHashMap<>(properties.getDataSources().size());
        for (StockLogShardingProperties.DataSourceConfig config : properties.getDataSources()) {
            dataSources.put(config.getName(), createHikariDataSource(config));
        }
        // 4 个逻辑库 × 8 张表 = 32 片；`${0..3}` / `${0..7}` 是 ShardingSphere 的内联区间语法
        String actualDataNodes = "pm_log_${0.." + (properties.getDatabaseCount() - 1) + "}.bc_stock_log_${0.."
                + (properties.getTableCountPerDatabase() - 1) + "}";

        ShardingTableRuleConfiguration tableRule = new ShardingTableRuleConfiguration(
                StockLogShardingRule.LOGIC_TABLE, actualDataNodes);
        tableRule.setDatabaseShardingStrategy(new StandardShardingStrategyConfiguration(
                SHARDING_COLUMN, DB_ALGORITHM_NAME));
        tableRule.setTableShardingStrategy(new StandardShardingStrategyConfiguration(
                SHARDING_COLUMN, TABLE_ALGORITHM_NAME));

        ShardingRuleConfiguration shardingRule = new ShardingRuleConfiguration();
        shardingRule.getTables().add(tableRule);
        // 库/表各一个算法实例：STANDARD 算法按"规则维度"返回单层名字（见算法类注释第二节）
        shardingRule.getShardingAlgorithms().put(DB_ALGORITHM_NAME,
                new AlgorithmConfiguration("CLASS_BASED", algorithmProps(
                        StockLogShardingAlgorithm.Mode.DATABASE)));
        shardingRule.getShardingAlgorithms().put(TABLE_ALGORITHM_NAME,
                new AlgorithmConfiguration("CLASS_BASED", algorithmProps(
                        StockLogShardingAlgorithm.Mode.TABLE)));

        Properties props = new Properties();
        // 关闭"数据源 schema 探测"以外的默认行为：dev 环境 SQL 打印按需打开（生产默认关）
        props.setProperty("sql-show", String.valueOf(properties.isSqlShow()));

        Collection<RuleConfiguration> rules = java.util.List.of(shardingRule);
        DataSource shardingDataSource = ShardingSphereDataSourceFactory.createDataSource(
                "buildcloud-material", dataSources, rules, props);
        log.info("[sharding] bc_stock_log 分片数据源已就绪：{} 库 × {} 表 = {} 片；actualDataNodes={}",
                properties.getDatabaseCount(), properties.getTableCountPerDatabase(),
                properties.getDatabaseCount() * properties.getTableCountPerDatabase(), actualDataNodes);
        return shardingDataSource;
    }

    /**
     * 分片规则的算法 props：用 CLASS_BASED 显式指定类与构造参数
     *
     * 为什么用 CLASS_BASED 而不是 {@code BC_STOCK_LOG_PROJECT_ID} 这种"类型名"：
     * 类型名方式要求算法类通过 SPI（`META-INF/services`）注册且**无参构造**；
     * 而本算法需要区分库/表两个实例。CLASS_BASED + `strategy` + `algorithmClassName` +
     * `mode` 参数是最直接、最不容易被 ShardingSphere 内部的"按 type 缓存单例"逻辑干扰的写法。
     */
    private static Properties algorithmProps(StockLogShardingAlgorithm.Mode mode) {
        Properties props = new Properties();
        props.setProperty("strategy", "STANDARD");
        props.setProperty("algorithmClassName", StockLogShardingAlgorithm.class.getName());
        props.setProperty("mode", mode.name());
        return props;
    }

    private static void validate(StockLogShardingProperties properties) {
        if (properties.getDataSources() == null || properties.getDataSources().isEmpty()) {
            throw new IllegalStateException("buildcloud.material.sharding.data-sources 未配置："
                    + "分片开启时必须提供 pm_log_0.." + (properties.getDatabaseCount() - 1) + " 的逻辑数据源清单");
        }
        if (properties.getDatabaseCount() * properties.getTableCountPerDatabase()
                != StockLogShardingRule.TOTAL_SHARD_COUNT) {
            // 算法按 4 × 8 的常量算，配置必须一致，否则"路由到的名字不在 actualDataNodes 里"
            throw new IllegalStateException("分片数量与算法不一致：databaseCount=" + properties.getDatabaseCount()
                    + " × tableCountPerDatabase=" + properties.getTableCountPerDatabase()
                    + " ≠ " + StockLogShardingRule.TOTAL_SHARD_COUNT
                    + "（StockLogShardingRule 当前按 4 库 × 8 表实现，改拓扑需同步改算法常量）");
        }
        if (properties.getDataSources().size() != properties.getDatabaseCount()) {
            throw new IllegalStateException("逻辑数据源数量必须等于 databaseCount："
                    + properties.getDataSources().size() + " != " + properties.getDatabaseCount());
        }
    }

    private static DataSource createHikariDataSource(StockLogShardingProperties.DataSourceConfig config) {
        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setPoolName("bc-shard-" + config.getName());
        hikariConfig.setJdbcUrl(config.getUrl());
        hikariConfig.setUsername(config.getUsername());
        hikariConfig.setPassword(config.getPassword());
        hikariConfig.setMaximumPoolSize(config.getMaxPoolSize());
        hikariConfig.setConnectionTimeout(config.getConnectionTimeoutMillis());
        // 连接校验：宁可启动时慢一点，也不要在"MySQL 空闲回收后第一个请求"上抛 stale connection
        // （4 个池 × 10 连接 = 40 个空闲连接，跨分钟级空闲很容易踩到）
        hikariConfig.setConnectionTestQuery("SELECT 1");
        // 自动提交：ShardingSphere 在需要时会自己开事务；本项目下这条数据源只做"解析 + 只读探测"
        hikariConfig.setAutoCommit(true);
        return new HikariDataSource(hikariConfig);
    }

}
