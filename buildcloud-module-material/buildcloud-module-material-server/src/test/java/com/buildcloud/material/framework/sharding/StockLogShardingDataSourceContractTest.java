package com.buildcloud.material.framework.sharding;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.ReflectionUtils;

import javax.sql.DataSource;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分片数据源「不抢占主 DataSource」的**结构契约**回归测试（W6-P5 缺陷 2）
 *
 * ========== 缺陷与三次修复尝试（每次都"启动成功、第一条业务 SQL 才 500"） ==========
 *
 * <pre>
 *   ① @Bean DataSource stockLogShardingDataSource(...)
 *      → 基座 DynamicDataSourceAutoConfiguration#dataSource 是无参 @ConditionalOnMissingBean
 *        （按 javax.sql.DataSource 类型判空）→ 主数据源 bean 被跳过 → 业务表全部 TableNotFoundException；
 *   ② 返回类型改窄成 ShardingSphereDataSource
 *      → MybatisPlusAutoConfiguration 的 @ConditionalOnSingleCandidate(DataSource.class) 见"两个候选、都没 @Primary"
 *        → 自动装配静默失效；加 @Primary 后 SqlSessionFactory 直接绑到 ShardingSphere，症状同 ①；
 *   ③ 去掉 @Primary、加 @Lazy
 *      → 仍然失败。--debug 的条件评估报告给出铁证：
 *          DynamicDataSourceAutoConfiguration#dataSource: Did not match:
 *            @ConditionalOnMissingBean (types: javax.sql.DataSource; SearchStrategy: all)
 *              found beans of type 'javax.sql.DataSource' stockLogShardingDataSource
 *   ⇒ 结论：只要分片数据源是**容器里一个 DataSource 类型的 bean**，基座主数据源就永远不会被创建。
 *      最终方案：分片数据源**不做 bean**，改由 {@link StockLogShardingDataSourceFactory} 按需创建。
 * </pre>
 *
 * ========== 本类锁定的契约 ==========
 *
 * | 编号 | 契约 |
 * | --- | --- |
 * | C1 | 分片框架包内**不得**再有返回 {@code javax.sql.DataSource} 的 {@code @Bean} 方法（这就是缺陷 2 的最小复现单元） |
 * | C2 | 分片数据源改由 {@code StockLogShardingDataSourceFactory#getDataSource()} 提供（懒构建 + 复用） |
 * | C3 | 主数据源 bean 名常量 = Spring Boot 约定的 {@code dataSource} |
 * | C4 | 主库 JdbcTemplate 兜底 bean 名为 {@code jdbcTemplate}，且只依赖 ObjectProvider（不得直接注入 DataSource） |
 * | C5 | 类内 @Primary 只允许出现在 primaryJdbcTemplate（分片相关 bean 一律不许 @Primary） |
 * | C6 | 必须存在启动期主数据源守卫（装配错位 → 启动即失败，而不是运行时 500） |
 *
 * 这些断言都跑在毫秒级、不依赖容器与中间件，不会像集成测试那样被环境"静默 skip"成假绿（lessons L3-16）。
 *
 * @author buildcloud
 */
public class StockLogShardingDataSourceContractTest {

    // ================================================================================
    // C1：分片包内不得有"返回 DataSource 的 @Bean 方法"
    // ================================================================================

    @Test
    @DisplayName("C1 分片包内不得声明返回 javax.sql.DataSource 的 @Bean（基座主数据源会被 @ConditionalOnMissingBean 跳过）")
    public void testNoDataSourceBeanInShardingPackage() {
        String[] configClassNames = {
                "com.buildcloud.material.framework.sharding.StockLogShardingDataSourceConfiguration",
                "com.buildcloud.material.framework.sharding.StockLogShardingDataSourceFactory",
                "com.buildcloud.material.framework.sharding.StockLogShardingRepository",
                "com.buildcloud.material.framework.sharding.StockLogShardingAlgorithm",
                "com.buildcloud.material.framework.sharding.StockLogShardingRule",
        };
        for (String className : configClassNames) {
            Class<?> type;
            try {
                type = Class.forName(className);
            } catch (ClassNotFoundException e) {
                throw new AssertionError("找不到分片类：" + className, e);
            }
            for (Method method : type.getDeclaredMethods()) {
                Bean bean = AnnotatedElementUtils.findMergedAnnotation(method, Bean.class);
                if (bean == null) {
                    continue;
                }
                assertFalse(DataSource.class.equals(method.getReturnType()),
                        type.getSimpleName() + "#" + method.getName()
                                + " 是返回 javax.sql.DataSource 的 @Bean："
                                + "基座 DynamicDataSourceAutoConfiguration#dataSource 的无参 @ConditionalOnMissingBean"
                                + "（按 DataSource 类型判空）会判成「已有数据源」，主数据源 bean 直接不创建，"
                                + "所有非 bc_stock_log 的业务表都会 TableNotFoundException。"
                                + "分片数据源请走 StockLogShardingDataSourceFactory，不要做成 bean");
            }
        }
    }

    // ================================================================================
    // C2：分片数据源由工厂提供（懒构建 + 复用 + 可关闭）
    // ================================================================================

    @Test
    @DisplayName("C2 分片数据源由 StockLogShardingDataSourceFactory 提供：懒构建、可关闭、对外 getDataSource()")
    public void testShardingDataSource_providedByLazyFactory() {
        Class<?> factory = StockLogShardingDataSourceFactory.class;

        assertNotNull(AnnotatedElementUtils.findMergedAnnotation(factory, Component.class),
                "工厂必须是 Spring 组件（业务方注入它，而不是注入 DataSource）");
        assertTrue(AutoCloseable.class.isAssignableFrom(factory),
                "工厂必须可关闭：容器销毁时释放 4 个分片 Hikari 池");
        assertFalse(DataSource.class.isAssignableFrom(factory),
                "工厂本身不能实现 DataSource —— 那又变回「容器里多一个 DataSource 类型 bean」的老问题");

        Method getter = ReflectionUtils.findMethod(factory, "getDataSource");
        assertNotNull(getter, "必须提供 getDataSource()");
        assertEquals("org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource",
                getter.getReturnType().getName(),
                "getDataSource() 必须返回真实的 ShardingSphere 数据源");

        // 懒构建守卫：必须暴露"是否已构建"的只读判断（避免健康检查顺手把 4 个池建起来）
        assertNotNull(ReflectionUtils.findMethod(factory, "isInitialized"),
                "必须提供 isInitialized()：让运维/健康检查能判断状态而不触发构建");
    }

    // ================================================================================
    // C3：主数据源 bean 名
    // ================================================================================

    @Test
    @DisplayName("C3 主数据源 bean 名常量是 Spring Boot 约定的 dataSource")
    public void testPrimaryDataSourceBeanName_isSpringBootConvention() {
        assertEquals("dataSource", StockLogShardingDataSourceConfiguration.PRIMARY_DATA_SOURCE_BEAN_NAME);
    }

    // ================================================================================
    // C4：主库 JdbcTemplate
    // ================================================================================

    @Test
    @DisplayName("C4 主库 JdbcTemplate 兜底 bean 名为 jdbcTemplate，且只依赖 ObjectProvider")
    public void testPrimaryJdbcTemplate_usesObjectProvider() {
        Method method = ReflectionUtils.findMethod(
                StockLogShardingDataSourceConfiguration.class, "primaryJdbcTemplate", ObjectProvider.class);
        assertNotNull(method, "必须声明 primaryJdbcTemplate(ObjectProvider) 兜底 bean");
        assertEquals(JdbcTemplate.class, method.getReturnType());

        Bean bean = AnnotatedElementUtils.findMergedAnnotation(method, Bean.class);
        assertNotNull(bean);
        assertEquals("jdbcTemplate", bean.name()[0],
                "bean 名必须是 jdbcTemplate（业务代码 @Resource JdbcTemplate 零改动的关键）");

        for (Method overload : StockLogShardingDataSourceConfiguration.class.getDeclaredMethods()) {
            if (!"primaryJdbcTemplate".equals(overload.getName())) {
                continue;
            }
            assertEquals(1, overload.getParameterTypes().length, "primaryJdbcTemplate 只允许一个 ObjectProvider 版本");
            assertFalse(DataSource.class.equals(overload.getParameterTypes()[0]),
                    "不得直接注入 DataSource：实测启动直接 NoSuchBeanDefinitionException");
        }
    }

    // ================================================================================
    // C5：@Primary 只允许出现在 primaryJdbcTemplate
    // ================================================================================

    @Test
    @DisplayName("C5 类内 @Primary 只出现在 primaryJdbcTemplate；分片相关 bean 一律不许 @Primary")
    public void testPrimaryAnnotations_areLimited() {
        java.util.Set<String> primaryMethods = new java.util.TreeSet<>();
        for (Method method : StockLogShardingDataSourceConfiguration.class.getDeclaredMethods()) {
            if (AnnotatedElementUtils.hasAnnotation(method, Primary.class)) {
                primaryMethods.add(method.getName());
            }
        }
        assertEquals(java.util.Set.of("primaryJdbcTemplate"), primaryMethods,
                "只有 primaryJdbcTemplate 可以 @Primary；分片相关 bean 一旦 @Primary，"
                        + "SqlSessionFactory 就会按类型取到 ShardingSphere");
    }

    // ================================================================================
    // C6：启动期守卫
    // ================================================================================

    @Test
    @DisplayName("C6 存在启动期主数据源守卫（装配错位 → 启动失败，而不是运行时 500）")
    public void testStartupGuardExists() {
        assertNotNull(ReflectionUtils.findMethod(StockLogShardingDataSourceConfiguration.class,
                        "stockLogPrimaryDataSourceGuard", org.springframework.context.ApplicationContext.class),
                "必须有启动期守卫：装配错位在编译期没有任何信号，只有启动断言能兜住");

        Class<?> guard = StockLogShardingDataSourceConfiguration.StockLogPrimaryDataSourceGuard.class;
        assertTrue(org.springframework.beans.factory.SmartInitializingSingleton.class.isAssignableFrom(guard),
                "守卫必须实现 SmartInitializingSingleton：等所有单例创建完再断言，避免把"
                        + "「主数据源还没轮到创建」误判成「主数据源不会被创建」");
    }

}
