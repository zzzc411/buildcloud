package com.buildcloud.material.framework.sharding;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 库存流水分片配置（`buildcloud.material.sharding.*`）
 *
 * ========== 为什么这些值可配而不是写死 ==========
 * 分片是**结构性配置**，改一次要配合建表/迁移/重启，但它必须能被"不开分片"的形态覆盖：
 * 1. **单测**（H2）：目标是"验证 ShardingSphere 真路由"，数据源是 H2 的三个内存 schema，
 *    库数量/表数量与生产一致（4×8），只是 JDBC URL 与账号不同；
 * 2. **dev/local**：连本机 `bc-mysql` 的 `pm_log_0..3`；
 * 3. **压测/生产**：连真实多库时，`data-sources` 换成 4 组真实实例地址即可，
 *    路由规则一个字都不用改（这正是 D18「单机多 schema 模拟」的价值所在）；
 * 4. **降级**（plan-w6 风险表里写明的回退）：若 ShardingSphere 与基座冲突，
 *    `enabled=false` 就回到单表 `ruoyi-pro.bc_stock_log`，业务代码只改一个注入点。
 *
 * ========== 为什么密码字段不写默认值 ==========
 * AGENTS R-1：真实密码绝不入库。本类只声明占位（`${MYSQL_PASSWORD}`），
 * 由 application-{profile}.yaml 从环境变量注入；模板文件里也没有字面量。
 *
 * @author buildcloud
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "buildcloud.material.sharding")
public class StockLogShardingProperties {

    /**
     * 分片总开关：false 时**完全退化**为单表 {@code ruoyi-vue-pro.bc_stock_log}
     *
     * 默认 true，与 spec §6.3 一致；降级路径见 plan-w6 的风险表。
     */
    private boolean enabled = true;

    /**
     * 是否启用 ShardingSphere 的 SQL 打印（调试路由用，默认关闭：打印的是改写后的真实 SQL，噪声大）
     */
    private boolean sqlShow = false;

    /**
     * 库数量（pm_log_0..3）
     */
    private int databaseCount = StockLogShardingRule.DATABASE_COUNT;

    /**
     * 每库表数量（bc_stock_log_0..7）
     */
    private int tableCountPerDatabase = StockLogShardingRule.TABLE_COUNT_PER_DATABASE;

    /**
     * 逻辑数据源清单：每个元素指向**同一个 MySQL 实例的不同 schema**（D18 的单机多 schema 模拟）
     *
     * 名字必须与 {@code actual-data-nodes} 里的 {@code ${pm_log_0..3}} 对应，
     * 否则 ShardingSphere 启动时报"找不到数据源"。
     */
    private List<DataSourceConfig> dataSources = new ArrayList<>();

    /**
     * 单个逻辑库的数据源配置
     */
    @Getter
    @Setter
    public static class DataSourceConfig {

        /**
         * 逻辑库名（pm_log_0..3），必须与物理表名里的库段一致
         */
        private String name;

        /**
         * JDBC URL（**不含** schema，schema 由分片改写后的 `库名.表名` 指定）
         *
         * 生产/开发形如
         * {@code jdbc:mysql://127.0.0.1:13306/?useSSL=false&serverTimezone=Asia/Shanghai}
         *
         * 单测形如 {@code jdbc:h2:mem:shard;MODE=MySQL;DB_CLOSE_DELAY=-1}（lessons L3-19：MODE 驼峰）
         */
        private String url;

        /**
         * 数据库账号
         */
        private String username;

        /**
         * 数据库密码（**只能来自环境变量**，见类注释）
         */
        private String password;

        /**
         * 连接池最大连接数（4 个逻辑库各自一份连接池，合计 4 × maxPoolSize 个物理连接）
         *
         * 默认 10：本地 MySQL 的 max_connections 默认 151，压测链路里 material 服务
         * 另有 master/slave 主数据源，4 × 10 = 40 是安全水位。
         */
        private int maxPoolSize = 10;

        /**
         * 连接超时（毫秒）
         */
        private long connectionTimeoutMillis = 30_000L;

    }

}
