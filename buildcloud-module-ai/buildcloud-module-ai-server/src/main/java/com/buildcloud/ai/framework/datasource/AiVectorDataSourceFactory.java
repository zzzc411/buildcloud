package com.buildcloud.ai.framework.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * PG 向量库数据源工厂（W7-P1）
 *
 * <h3>为什么是工厂而不是 @Bean（本项目第三次踩这个坑）</h3>
 * <p>第三方 {@code dynamic-datasource-spring-boot-starter} 的主数据源装配条件是
 * {@code @ConditionalOnMissingBean(DataSource.class)}。实测结论（W6-P2 与本次 W7-P1 两次验证）：</p>
 * <ul>
 *   <li>只要容器里**存在任意一个**类型可赋给 {@code DataSource} 的 bean（哪怕声明返回
 *       {@code HikariDataSource}、哪怕加 {@code @Lazy}），基座主数据源就会被跳过；</li>
 *   <li>{@code @Primary} 只解决「注入歧义」，**不解决** {@code @ConditionalOnMissingBean} 的存在性判断；</li>
 *   <li>后果不是报错，而是所有业务 SQL 静默打错库（表象是「表不存在」），极难排查。</li>
 * </ul>
 *
 * <p><b>唯一可靠的解法：让 PG 数据源根本不出现在 Spring 容器里</b>——由本工厂在首次使用时
 * 手动构建（懒 + 双检锁），再把 {@code JdbcTemplate} 交给调用方。代价是要自己管生命周期
 * （见 {@link #close()}），换来的是基座主数据源 100% 不被影响。</p>
 *
 * <h3>为什么 JdbcTemplate 也不做成 bean</h3>
 * <p>JdbcTemplate 本身不是 DataSource，做成 bean 无风险；但它是**绑定 PG 的**，
 * 如果叫 {@code jdbcTemplate} 还会跟基座/其它模块的同名 bean 撞车。所以统一由工厂提供，
 * 注入方通过 {@link #jdbcTemplate()} 取用，语义清晰：「这是 PG 的 JdbcTemplate」。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class AiVectorDataSourceFactory {

    /** 配置键前缀（PG 连接信息） */
    private static final String PROP_PREFIX = "buildcloud.ai.vector-datasource.";

    private final Environment environment;

    /** 懒初始化的数据源（volatile + 双检锁，保证多线程下只建一次） */
    private volatile HikariDataSource dataSource;

    /** 懒初始化的 JdbcTemplate */
    private volatile JdbcTemplate jdbcTemplate;

    public AiVectorDataSourceFactory(Environment environment) {
        this.environment = environment;
    }

    /**
     * 取 PG 的 JdbcTemplate（首次调用时建池）
     *
     * @return 绑定 PG 的 JdbcTemplate
     */
    public JdbcTemplate jdbcTemplate() {
        if (jdbcTemplate == null) {
            synchronized (this) {
                if (jdbcTemplate == null) {
                    jdbcTemplate = new JdbcTemplate(dataSource());
                }
            }
        }
        return jdbcTemplate;
    }

    /**
     * 取 PG 数据源（首次调用时建池）
     *
     * @return Hikari 连接池
     */
    public HikariDataSource dataSource() {
        if (dataSource == null) {
            synchronized (this) {
                if (dataSource == null) {
                    dataSource = build();
                }
            }
        }
        return dataSource;
    }

    private HikariDataSource build() {
        String url = environment.getRequiredProperty(PROP_PREFIX + "url");
        String username = environment.getRequiredProperty(PROP_PREFIX + "username");
        String driver = environment.getProperty(PROP_PREFIX + "driver-class-name",
                "org.postgresql.Driver");

        // 密码读取的三级兜底（按优先级）：
        //   ① 配置项 buildcloud.ai.vector-datasource.password（生产环境由 yaml 引用 ${POSTGRES_PASSWORD}）
        //   ② 环境变量 POSTGRES_PASSWORD（直接读 System.getenv）
        //   ③ 空串（会连接失败，但错误信息更明确）
        //
        // 为什么要 ② 这一层（W7-P1 实测踩坑）：在单测环境用 BaseDbUnitTest 时，
        // 它的内嵌 Application 属性源很窄，yaml 里的 `${POSTGRES_PASSWORD:}` 占位符
        // **解析不到系统环境变量**（调试日志能看到 env.POSTGRES_PASSWORD 有值，但
        // Environment.getProperty 返回空）。直接读 System.getenv 绕开这层不确定性，
        // 也让「用 cmd set 注入密码跑测试」这条纪律（lessons L3-16）真正生效。
        String password = environment.getProperty(PROP_PREFIX + "password");
        if (password == null || password.isEmpty()) {
            password = System.getenv("POSTGRES_PASSWORD");
        }
        if (password == null) {
            password = "";
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driver);
        // 池子调小：向量库只有「批量写 chunk」与「单次 topK 查询」两种负载，
        // 并发远低于业务库；PG 的每个连接约 8MB 内存，本项目用不到大池
        config.setMaximumPoolSize(10);
        config.setMinimumIdle(2);
        config.setPoolName("AiVectorPool");
        config.setConnectionTimeout(10_000);
        // PG 的连接校验语法（MySQL 的 SELECT 1 FROM DUAL 在 PG 上会报错）
        config.setConnectionTestQuery("SELECT 1");
        // 池名带业务标识，便于 docker stat / pg_stat_activity 里认出来
        config.addDataSourceProperty("ApplicationName", "buildcloud-ai-rag");

        log.info("[aiVectorDataSource][PG 向量库连接池已创建 url={} maxPool=10]", url);
        return new HikariDataSource(config);
    }

    /**
     * 应用关闭时释放连接池（由 Spring 调用；本类实现 AutoCloseable 后容器会自动回调）
     */
    public void close() {
        HikariDataSource ds = this.dataSource;
        if (ds != null && !ds.isClosed()) {
            ds.close();
            log.info("[aiVectorDataSource][PG 向量库连接池已关闭]");
        }
    }
}
