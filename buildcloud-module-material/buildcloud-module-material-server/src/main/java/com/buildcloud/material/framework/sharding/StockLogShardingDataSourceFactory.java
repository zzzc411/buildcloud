package com.buildcloud.material.framework.sharding;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.apache.shardingsphere.driver.jdbc.core.datasource.ShardingSphereDataSource;
import org.springframework.stereotype.Component;

import java.sql.SQLException;

/**
 * 分片数据源的**懒加载工厂**：bean 名对外仍是 {@code stockLogShardingDataSource} 的使用方只认这个工厂
 *
 * ========== 为什么不能直接把这个 ShardingSphere 数据源注册成 Spring bean（W6-P5 三次回归的结论） ==========
 *
 * 这是缺陷 2「分片数据源抢占主 DataSource」的**最终修复形态**。前三次尝试与失败原因：
 * <pre>
 *   ① {@code @Bean DataSource stockLogShardingDataSource(...)}
 *      → 基座 DynamicDataSourceAutoConfiguration#dataSource 上的是无参
 *        @ConditionalOnMissingBean（按 javax.sql.DataSource 类型判空）→ 主数据源 bean 被跳过
 *        → MyBatis 拿到 ShardingSphere → 所有非 bc_stock_log 的表 TableNotFoundException；
 *   ② 把返回类型改窄成 ShardingSphereDataSource（不进 DataSource 类型推断）
 *      → MybatisPlusAutoConfiguration 的 @ConditionalOnSingleCandidate(DataSource.class) 看到
 *        "两个候选、都没 @Primary" → 自动装配静默不装配；加了 @Primary 之后 SqlSessionFactory
 *        直接绑到 ShardingSphere 上，症状与 ① 相同；
 *   ③ 再去掉 @Primary、改加 @Lazy（让容器刷新期看不到它）
 *      → **仍然失败**。带 --debug 的条件评估报告给出铁证：
 *          DynamicDataSourceAutoConfiguration#dataSource: Did not match:
 *            @ConditionalOnMissingBean (types: javax.sql.DataSource; SearchStrategy: all)
 *              found beans of type 'javax.sql.DataSource' stockLogShardingDataSource
 *        也就是说：只要分片数据源是**容器里的一个 DataSource 类型 bean**（哪怕 @Lazy），
 *        基座主数据源就永远不会被创建。
 * </pre>
 *
 * ========== 结论：分片数据源**不能是 bean** ==========
 * 它必须以"普通对象"的形式由业务方按需创建/持有，容器里"DataSource 类型的 bean"只允许有基座那一个。
 * 本类因此不再是 {@code DataSource} bean，而是一个**工厂**：
 * <pre>
 *   StockLogShardingDataSourceFactory#getDataSource()  → 首次调用时构建（懒 + 双检锁），之后复用
 * </pre>
 * 这与 ADR-007 的原意一致（分片数据源只在 {@link StockLogShardingRepository} 这条链路上用），
 * 只是把"用 Spring 管理"降级成"用工厂管理"——换来的是**主数据源装配不会被动摇**这个硬保证。
 *
 * ========== 生命周期 ==========
 * 构建失败（配置漂移 / MySQL 不可达）时抛 {@link IllegalStateException}，调用方拿到的是明确原因；
 * 关闭由容器回调 {@link #close()}（实现 {@code AutoCloseable}，Spring 会自动调用 destroy 方法）。
 * 未使用过的实例不会被构建，也就不会在启动时白建 4 个 Hikari 池（W6-P5 实测：分片关闭时启动日志里
 * 再无 {@code bc-shard-pm_log_*} 连接池）。
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class StockLogShardingDataSourceFactory implements AutoCloseable {

    /**
     * 延迟获取配置：{@link StockLogShardingProperties} 只由
     * {@code StockLogShardingDataSourceConfiguration}（{@code sharding.enabled=true} 才装配）注册，
     * 若这里直接构造器注入，**分片关闭时整个应用起不来**（NoSuchBeanDefinitionException）。
     * 用 {@link ObjectProvider} 把"要配置"推迟到真正构建那一刻；分片关闭时本 bean 永远不会被触发构建。
     */
    private final ObjectProvider<StockLogShardingProperties> propertiesProvider;

    /**
     * 真实数据源（懒初始化；{@code volatile} + 双检锁，避免多消费线程并发首次构建出两套连接池）
     */
    private volatile ShardingSphereDataSource dataSource;

    public StockLogShardingDataSourceFactory(ObjectProvider<StockLogShardingProperties> propertiesProvider) {
        this.propertiesProvider = propertiesProvider;
    }

    /**
     * 获取分片数据源（首次调用时构建）
     *
     * @return ShardingSphere 逻辑数据源（SQL 写 bc_stock_log，物理落到 32 片）
     * @throws IllegalStateException 构建失败（配置漂移 / 数据源不可达），消息里带根因
     */
    public ShardingSphereDataSource getDataSource() {
        ShardingSphereDataSource current = dataSource;
        if (current == null) {
            synchronized (this) {
                current = dataSource;
                if (current == null) {
                    StockLogShardingProperties properties = propertiesProvider.getIfAvailable();
                    if (properties == null) {
                        throw new IllegalStateException("分片数据源不可用：buildcloud.material.sharding.enabled=false，"
                                + "配置（StockLogShardingProperties）未装配。要用分片请显式打开开关");
                    }
                    try {
                        current = StockLogShardingDataSourceConfiguration.buildShardingDataSource(properties);
                    } catch (SQLException e) {
                        throw new IllegalStateException("分片数据源构建失败（pm_log_0.."
                                + (properties.getDatabaseCount() - 1) + " 不可达或配置漂移）：" + e.getMessage(), e);
                    }
                    dataSource = current;
                }
            }
        }
        return current;
    }

    /**
     * 是否已经构建过（健康检查/运维接口用，避免"看一眼状态就把连接池建起来"）
     *
     * @return true = 已构建
     */
    public boolean isInitialized() {
        return dataSource != null;
    }

    /**
     * 容器关闭时释放分片连接池（未构建过则什么都不做）
     */
    @Override
    public synchronized void close() {
        ShardingSphereDataSource current = dataSource;
        if (current == null) {
            return;
        }
        try {
            current.close();
            log.info("[sharding] 分片数据源已关闭");
        } catch (SQLException e) {
            log.warn("[sharding] 分片数据源关闭失败（忽略，进程即将退出）：{}", e.getMessage());
        } finally {
            dataSource = null;
        }
    }

}
