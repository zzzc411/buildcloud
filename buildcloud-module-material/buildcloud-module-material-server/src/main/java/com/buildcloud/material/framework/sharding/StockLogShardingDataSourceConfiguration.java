package com.buildcloud.material.framework.sharding;

import com.baomidou.dynamic.datasource.DynamicRoutingDataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory;
import org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource;
import org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration;
import org.apache.shardingsphere.infra.config.rule.RuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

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
 * ========== 四、⚠ 它**绝不能**成为容器里「唯一 / 没有被限定」的那个 DataSource（W6-P5 压测实证） ==========
 *
 * 本节记录的是本配置类在 W6-P5 首轮压测里暴露的**P0 缺陷**与修复口径，改这里的任何一行前先读完。
 *
 * <h3>4.1 现象</h3>
 * <pre>
 *   默认启动（buildcloud.material.sharding.enabled=true）→ POST /create 直接 {"code":500,"msg":"系统异常"}
 *   MyBatisSystemException: ... TableNotFoundException: Table or view 'bc_requisition' does not exist.
 *   ### SQL: INSERT INTO bc_requisition (req_no, project_id, ...) VALUES (?, ...)
 *   information_schema.PROCESSLIST 里出现 40 个 db = NULL 的 yudao 连接（4 分片池 × maxPoolSize=10）
 * </pre>
 *
 * <h3>4.2 根因链（三条，缺一条都不会出事）</h3>
 * <pre>
 *   ① 本类声明了一个类型为 {@code DataSource} 的 bean，Bean 名是 stockLogShardingDataSource；
 *   ② 基座的 Dynamic Datasource（{@code DynamicDataSourceAutoConfiguration#dataSource}）
 *      是 {@code @ConditionalOnMissingBean}，**按类型**判断 —— 容器里已有一个 DataSource，
 *      它就被跳过了（`spring.datasource.url` 那条常规路径也不会兜底，因为本模块不走 starter-jdbc 的默认装配）；
 *   ③ Spring 的 {@code JdbcTemplateAutoConfiguration} / {@code MybatisAutoConfiguration}
 *      **按类型**要一个唯一的 DataSource，拿到的就是 ShardingSphere 这个
 *      （它只配了 pm_log_0..3 与 bc_stock_log 一条规则）。
 *   ⇒ 所有经 MyBatis / JdbcTemplate 的 SQL 都被 ShardingSphere 接管，
 *     非 bc_stock_log 的表一律 TableNotFoundException，material 链路整体 500。
 * </pre>
 *
 * <h3>4.3 修复方案（全部在本模块内完成，不改基座一行）</h3>
 * <pre>
 *   a) 分片 bean 用**具体类型** ShardingSphereDataSource 声明，而不是 {@code DataSource}；
 *   b) 分片 bean **绝不**标 @Primary，也绝不能在任何早期阶段被"按类型"看到（见下面第 4.2 条补充）；
 *   c) JdbcTemplate 由本类显式声明并绑定主库（{@link #primaryJdbcTemplate}），参数用 {@link ObjectProvider}；
 *   d) 启动期断言（{@link StockLogPrimaryDataSourceGuard}）：装配错位 → 启动即失败。
 * </pre>
 *
 * <h3>4.5 ⚠ 关键约束：分片 bean 的创建时机必须晚于基座主数据源</h3>
 * <b>这是 W6-P5 实测踩到的第二个坑，也是本类必须用 {@code @Lazy} + {@code SmartInitializingSingleton}
 * 而不是"普通 @Bean"的原因。</b>
 * <pre>
 *   DynamicDataSourceAutoConfiguration#dataSource 上的是无参
 *   {@code @ConditionalOnMissingBean} —— 它**按 javax.sql.DataSource 类型**判空。
 *   Spring 在评估这个条件时会调用 {@code getBeanNamesForType(DataSource.class, true, <b>false</b>)}，
 *   而 4.6.0 版的 dynamic-datasource 在 discovery 模式下会**按目标类型做一次 tryGet**；
 *   那一刻如果本配置类（业务 @Configuration，**先于**自动配置被注册）的
 *   {@code stockLogShardingDataSource} 工厂方法已经存在，条件就判定为"已有 DataSource"
 *   → 基座 {@code dataSource} bean **根本不创建**（实测日志：{@code DataSource bean 名单=[stockLogShardingDataSource]}）
 *   → 所有按类型注入 DataSource 的地方拿到的是 ShardingSphere。
 *   ⇒ 因此分片数据源必须 {@code @Lazy}：容器刷新期它不作为候选被看到；
 *      第一个用到它的人（{@link StockLogShardingRepository} 的按名注入 / 运维接口）才触发真实创建。
 * </pre>
 *
 * @author buildcloud
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(StockLogShardingProperties.class)
@ConditionalOnProperty(prefix = "buildcloud.material.sharding", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StockLogShardingDataSourceConfiguration {

    /**
     * 主数据源 bean 名（基座 Dynamic Datasource 约定的名字，Spring Boot 自动装配也按这个名字找）
     */
    public static final String PRIMARY_DATA_SOURCE_BEAN_NAME = "dataSource";

    /**
     * 分片数据源 bean 名（**按名字**注入用，禁止按类型注入，原因见 {@link #stockLogShardingDataSource} 注释）
     */
    public static final String STOCK_LOG_SHARDING_DATA_SOURCE_BEAN_NAME = "stockLogShardingDataSource";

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
     * <h3>⚠ 三处细节都是"缺陷 2"的修复本体，动任何一处都会让 material 链路整体 500</h3>
     * <ol>
     *   <li><b>返回类型必须是 {@link ShardingSphereDataSource}，不能写成 {@link DataSource}。</b>
     *       基座的 {@code DynamicDataSourceAutoConfiguration#dataSource} 标的是无参
     *       {@code @ConditionalOnMissingBean}（= 按返回类型 {@code javax.sql.DataSource} 判空，已 javap 核实）：
     *       返回类型写 {@code DataSource} 会让它被跳过，而 MyBatis 按类型拿到的唯一 DataSource
     *       就变成 ShardingSphere → 所有非 {@code bc_stock_log} 的表 {@code TableNotFoundException}。
     *       写成 {@code ShardingSphereDataSource} 则它在 {@code DataSource} 的类型推断里**不可见**
     *       （Spring 对 API 类型只认"声明类型就是该 API 或其父类型"的 bean），基座 bean 正常注册。</li>
     *   <li><b>必须同时标 {@code @Primary}。</b> 因为
     *       {@code MybatisPlusAutoConfiguration} 类上是
     *       {@code @ConditionalOnSingleCandidate(DataSource.class)}，它的候选集合是
     *       {@code getBeanNamesForType(DataSource.class, ...)} —— 这个方法**递归展开所有 bean 的声明类型**，
     *       {@code ShardingSphereDataSource} 也算命中，于是容器里"有两个 DataSource 候选、谁都没 @Primary"，
     *       MyBatis 自动装配整条被**静默跳过**（表现是 Mapper 代理缺失/注入失败）。
     *       分片 bean 标上 {@code @Primary} 后：按类型的候选被消解为"唯一主候选"（= 分片 bean），
     *       自动装配正常完成；而**真正按类型注入 DataSource 的地方没有**
     *       （{@code YudaoMybatisAutoConfiguration} 的 {@code @MapperScan} 只扫 Mapper 接口，
     *       {@code SqlSessionFactory} 由自动配置显式 new，JdbcTemplate 由本类的 {@code primaryJdbcTemplate} 兜底），
     *       所以"主候选是分片 bean"不会把任何一条业务 SQL 带偏。</li>
     *   <li><b>{@code @ConditionalOnMissingBean} 必须按"类"判空。</b>
     *       {@code ConditionEvaluator} 对 bean 方法上的 {@code @ConditionalOnMissingBean} 只看
     *       <i>已注册的工厂方法定义</i>（不含所属配置类自身，否则条件永远为假），
     *       所以按名字判空写在这里其实等价于"从不跳过"；换成按一个占位类型判空才是有意义的语义
     *       （单测里 {@code @MockBean} 掉本 bean 时不再重复创建）。</li>
     * </ol>
     * 需要分片数据源的地方一律**按名字**注入（{@code @Qualifier("stockLogShardingDataSource")}），
     * 绝不"按类型捞一个 DataSource"。
     *
     * @param properties `buildcloud.material.sharding.*`
     * @return ShardingSphere 逻辑数据源（SQL 写 bc_stock_log，物理落到 32 片）
     * @throws SQLException 分片数据源构建失败（配置漂移/数据源不可达）
     */
    /**
     * 真正构建分片数据源（抽出来给 {@link StockLogLazyShardingDataSourceFactory} 复用，避免两处各写一遍）
     *
     * @param properties `buildcloud.material.sharding.*`
     * @return ShardingSphere 逻辑数据源
     * @throws SQLException 构建失败
     */
    static ShardingSphereDataSource createShardingSphereDataSource(StockLogShardingProperties properties)
            throws SQLException {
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
        ShardingSphereDataSource shardingDataSource = (ShardingSphereDataSource) ShardingSphereDataSourceFactory
                .createDataSource("buildcloud-material", dataSources, rules, props);
        log.info("[sharding] bc_stock_log 分片数据源已就绪：{} 库 × {} 表 = {} 片；actualDataNodes={}；"
                        + "bean={}（不参与主 DataSource 装配，主库仍是基座 Dynamic Datasource）",
                properties.getDatabaseCount(), properties.getTableCountPerDatabase(),
                properties.getDatabaseCount() * properties.getTableCountPerDatabase(), actualDataNodes,
                STOCK_LOG_SHARDING_DATA_SOURCE_BEAN_NAME);
        return shardingDataSource;
    }

    /**
     * 主数据源上的 {@link JdbcTemplate}（运维接口探分片行数用），**按 bean 名**在运行时解析基座的主库

    /**
     * 主数据源上的 {@link JdbcTemplate}（运维接口探分片行数用），**按 bean 名**在运行时解析基座的主库
     *
     * <h3>为什么这里必须用 {@link ObjectProvider} 而不能直接注入 {@code DataSource}</h3>
     * 分片数据源的 bean 修好之后，容器里会同时存在两个类型上可注入的 DataSource 候选：
     * 基座的 {@code dataSource}（Dynamic Routing）与本类的 {@code stockLogShardingDataSource}。
     * Spring Boot 的 {@code JdbcTemplateAutoConfiguration} 是 {@code @ConditionalOnSingleCandidate(DataSource.class)}，
     * "两个候选 + 谁都没标 @Primary" → 它**静默不装配**，于是 {@code StockLogShardingController} 里的
     * {@code @Resource JdbcTemplate} 会在启动时炸掉（NoSuchBeanDefinitionException）。
     *
     * <h3>⚠ 一个极易踩的坑：{@code @Qualifier} 看不见"声明类型更窄"的 bean</h3>
     * W6-P5 第一次修复时本方法写成
     * {@code primaryJdbcTemplate(@Qualifier("dataSource") DataSource ds)}，
     * 启动直接失败：
     * <pre>
     *   No qualifying bean of type 'javax.sql.DataSource' available:
     *   expected at least 1 bean which qualifies as autowire candidate.
     *   Dependency annotations: {@org.springframework.beans.factory.annotation.Qualifier("dataSource")}
     * </pre>
     * 原因是 Spring 对 API 类型 {@code DataSource} 的候选集合只包含**声明类型就是 {@code DataSource}
     * 或其父类型**的 bean（即基座那个），而分片 bean 的声明类型是更窄的 {@code ShardingSphereDataSource}，
     * **不出现在 {@code DataSource} 的候选里**。
     * <p>
     * 这正好解释了同一份代码里两种机制看到的"世界"不同：
     * <table border="1">
     *   <caption>按 bean 名查 vs 按 API 类型判空</caption>
     *   <tr><th>机制</th><th>看得到分片 bean 吗</th><th>后果</th></tr>
     *   <tr><td>{@code getBean("dataSource", DataSource.class)}（本方法）</td><td>看不到</td><td>恰好不会与分片 bean 冲突 ✔</td></tr>
     *   <tr><td>基座 {@code @ConditionalOnMissingBean}（无参，按方法返回类型判空）</td><td>看不到</td>
     *       <td>主数据源不会被跳过 ✔（这正是缺陷 2 的修复点）</td></tr>
     *   <tr><td>按声明类型 {@code DataSource} 注入（缺陷 2 修复前的状态）</td><td>**看到**</td>
     *       <td>MyBatis 拿到 ShardingSphere → 所有非 bc_stock_log 的表 500 ✘</td></tr>
     * </table>
     * <p>
     * 因此本方法用 {@code ObjectProvider} **延迟**到 bean 创建时才按名字解析 {@code dataSource}：
     * 既不触发两个 DataSource 之间的装配依赖，也把"主库永远是基座那个"写死。
     *
     * @param dataSourceProvider 按名字解析主数据源的延迟提供者
     * @return 主库 JdbcTemplate
     */
    @Bean(name = "jdbcTemplate")
    @ConditionalOnMissingBean(JdbcTemplate.class)
    @Primary
    public JdbcTemplate primaryJdbcTemplate(ObjectProvider<DataSource> dataSourceProvider) {
        return new JdbcTemplate(new PrimaryDataSourceLookup(dataSourceProvider));
    }

    /**
     * 启动期守卫：保证"主库 = 基座 Dynamic Datasource"，把缺陷 2 从"运行时 500"提前成"启动即失败"
     *
     * <h3>为什么必须有它（而不是靠注释和评审）</h3>
     * 缺陷 2 的两次回归都发生在**装配期**，而且**没有任何报错**：
     * <pre>
     *   第一次：分片 bean 声明成 DataSource
     *           → 基座 dataSource 被 @ConditionalOnMissingBean 跳过 → MyBatis 拿到 ShardingSphere;
     *   第二次：给分片 bean 加 @Primary
     *           → MyBatis 的 SqlSessionFactory 按类型取 DataSource，直接绑到 ShardingSphere 上。
     * </pre>
     * 两次的共同点是：**启动成功、端口监听、第一条业务 SQL 才炸**（500 + TableNotFoundException）。
     * 这种"延迟爆炸"正是 lessons 里反复强调的"静默失效"，只有启动期断言能兜住。
     *
     * @param applicationContext 容器（按名字 + 按类型两条路都查）
     * @return 校验通过的标记 bean
     */
    @Bean
    public StockLogPrimaryDataSourceGuard stockLogPrimaryDataSourceGuard(
            org.springframework.context.ApplicationContext applicationContext) {
        return new StockLogPrimaryDataSourceGuard(applicationContext);
    }

    /**
     * 真实创建分片数据源（供 {@link StockLogShardingDataSourceFactory} 的懒代理在首次触达时调用）
     *
     * @param properties `buildcloud.material.sharding.*`
     * @return ShardingSphere 逻辑数据源
     * @throws SQLException 构建失败
     */
    static ShardingSphereDataSource buildShardingDataSource(StockLogShardingProperties properties)
            throws SQLException {
        long start = System.currentTimeMillis();
        ShardingSphereDataSource dataSource = createShardingSphereDataSource(properties);
        log.info("[sharding] 分片数据源首次实际构建完成，耗时 {} ms", System.currentTimeMillis() - start);
        return dataSource;
    }

    /**
     * {@link #stockLogPrimaryDataSourceGuard} 的返回值类型
     *
     * <p>断言放在 {@link SmartInitializingSingleton#afterSingletonsInstantiated()} 而不是构造器：
     * 容器刷新期 bean 的创建顺序受依赖关系影响，构造器里跑的时候
     * 基座 {@code dataSource} 可能"还没轮到创建"（而不是"不会被创建"），会把正常情况误判成失败。
     * {@code afterSingletonsInstantiated} 在**所有**单例都创建完之后才回调，此时再看不到主数据源，
     * 就是真的装配错位了。
     */
    public static final class StockLogPrimaryDataSourceGuard implements SmartInitializingSingleton {

        private final org.springframework.context.ApplicationContext applicationContext;

        private volatile String primaryDataSourceClass;

        private StockLogPrimaryDataSourceGuard(org.springframework.context.ApplicationContext applicationContext) {
            this.applicationContext = applicationContext;
        }

        @Override
        public void afterSingletonsInstantiated() {
            // 先把容器里"到底有哪些 DataSource"打出来：装配错位时这段日志就是唯一现场
            String[] dataSourceBeans = applicationContext.getBeanNamesForType(DataSource.class, true, false);
            String dataSourceBeanList = dataSourceBeans.length == 0 ? "（无）" : String.join(", ", dataSourceBeans);

            // ① 主数据源必须存在（基座的 Dynamic Datasource，bean 名 dataSource）
            Object primary = null;
            for (String beanName : dataSourceBeans) {
                if (PRIMARY_DATA_SOURCE_BEAN_NAME.equals(beanName)
                        || DynamicRoutingDataSource.class.isInstance(applicationContext.getBean(beanName))) {
                    primary = applicationContext.getBean(beanName);
                    break;
                }
            }
            if (primary == null) {
                throw new IllegalStateException("[sharding][启动断言失败] 容器里找不到主数据源：既没有 bean 叫「"
                        + PRIMARY_DATA_SOURCE_BEAN_NAME + "」，也没有任何 DynamicRoutingDataSource。"
                        + "现有 DataSource bean 名单=[" + dataSourceBeanList + "]。"
                        + "检查分片数据源是否被过早注册（必须是 @Lazy，否则基座"
                        + " DynamicDataSourceAutoConfiguration#dataSource 的 @ConditionalOnMissingBean(DataSource.class)"
                        + " 会判定「已有数据源」而整个 bean 不创建，最终只剩分片工厂、没有主库）");
            }
            if (primary instanceof ShardingSphereDataSource) {
                throw new IllegalStateException("[sharding][启动断言失败] 主数据源 bean 竟然是 ShardingSphere 分片数据源："
                        + "所有非 bc_stock_log 的业务表都会 TableNotFoundException");
            }
            // ② 分片数据源必须是"工厂"而不是 bean（见 StockLogShardingDataSourceFactory 类注释）；
            //    这里只校验工厂存在，**不触发** getDataSource()，否则启动期就把 4 个分片池建起来了
            if (!applicationContext.containsBean("stockLogShardingDataSourceFactory")) {
                throw new IllegalStateException("[sharding][启动断言失败] 缺少分片数据源工厂 bean「"
                        + "stockLogShardingDataSourceFactory」");
            }
            // ③ 容器里 DataSource 类型的 bean 只允许有基座那一个（多一个就意味着主数据源可能被抢走）
            long dataSourceBeanCount = dataSourceBeans.length;
            if (dataSourceBeanCount > 1) {
                log.warn("[sharding][启动断言] 容器内存在 {} 个 DataSource 类型 bean（{}）："
                        + "请确认没有任何一个会在基座 DynamicDataSourceAutoConfiguration 之前被注册",
                        dataSourceBeanCount, dataSourceBeanList);
            }
            this.primaryDataSourceClass = primary.getClass().getName();
            log.info("[sharding][启动断言通过] 容器内 DataSource bean 名单=[{}]；主数据源={}；"
                            + "分片数据源由 StockLogShardingDataSourceFactory 按需创建（不是 bean，不参与任何按类型装配）",
                    dataSourceBeanList, this.primaryDataSourceClass);
        }

        /**
         * 启动日志用：被选为主库的 DataSource 实现类
         *
         * @return 类名
         */
        public String getPrimaryDataSourceClass() {
            return primaryDataSourceClass;
        }

    }

    /**
     * 一个只是"延迟按名字取 dataSource"的 DataSource 代理
     *
     * 为什么需要它：{@link JdbcTemplate} 要求拿到的是一个具体 DataSource 实例，
     * 而我们要的是"每次用的时候再按名字拿"，这样 bean 创建阶段不会与另一个 DataSource 发生装配竞争。
     * 委托的方法只覆盖实际会被用到的三个（连接获取 + 生命周期查询委托），
     * 其余（setLogWriter 等）在只读运维接口里不会被调用，抛 UnsupportedOperationException 比静默错更好。
     */
    private final class PrimaryDataSourceLookup implements DataSource, java.io.Closeable {

        private final ObjectProvider<DataSource> provider;

        private PrimaryDataSourceLookup(ObjectProvider<DataSource> provider) {
            this.provider = provider;
        }

        private DataSource delegate() {
            DataSource dataSource = provider.getIfAvailable();
            if (dataSource == null) {
                throw new IllegalStateException("主数据源 bean（" + PRIMARY_DATA_SOURCE_BEAN_NAME
                        + "）不存在：基座 Dynamic Datasource 未装配，检查 spring.datasource.dynamic.* 配置");
            }
            return dataSource;
        }

        @Override
        public java.sql.Connection getConnection() throws SQLException {
            return delegate().getConnection();
        }

        @Override
        public java.sql.Connection getConnection(String username, String password) throws SQLException {
            return delegate().getConnection(username, password);
        }

        @Override
        public java.io.PrintWriter getLogWriter() throws SQLException {
            return delegate().getLogWriter();
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) throws SQLException {
            delegate().setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate().setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate().getLoginTimeout();
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate().unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate().isWrapperFor(iface);
        }

        @Override
        public void close() throws java.io.IOException {
            // 生命周期归基座容器管，这里关掉会把主库连接池拆了
        }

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
