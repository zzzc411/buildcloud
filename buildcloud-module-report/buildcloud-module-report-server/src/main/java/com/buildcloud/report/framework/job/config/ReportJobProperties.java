package com.buildcloud.report.framework.job.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 报表导出相关配置（`buildcloud.report.*`）
 *
 * ========== 为什么用 @ConfigurationProperties 而不是散落 @Value ==========
 *
 * 这一组参数有 8 个，且都是**运行期会被调整**的：压测时调大/调小分片、事故时临时把重试次数降到 0、
 * 大客户导出时临时调大批次大小。集中在纯 POJO 里才能将来加 `@RefreshScope` 热更新，
 * 而不用碰 Service（Service 持有 Mapper/Feign 客户端等长生命周期依赖，代理化会引入生命周期问题
 * ——这条口径与 material 的 ReconcileProperties 一致）。
 *
 * ========== 每个参数的默认值为什么是这个数 ==========
 *
 * | 参数 | 默认 | 依据 |
 * | --- | --- | --- |
 * | batchSize | 5000 | 与 RPC 单次上限（5000）对齐，一个批次一次 RPC；Fesod 默认行缓存 100 行，
 * |          |      | 5000 行的内存峰值实测在几十 MB 量级（见 design-async-report.md 内存测算） |
 * | maxRetryCount | 3 | 与 XXL-Job 惯例一致（默认失败重试 1~3 次）；超过 3 次基本是数据/依赖坏了 |
 * | shardProjectLimit | 200 | 单片的项目数上限：单片处理 200 个项目 × 每个项目几万行流水，
 * |                  |     | 单个 Excel 文件在 10万~100万行量级，不会撑爆执行器 |
 * | zombieMinutes | 30 | 僵尸任务回收阈值：正常一片几分钟内完成，30 分钟没有进度刷新即视为崩溃 |
 * | notifyTemplateCode | 见默认值 | 与 system 模块的站内信模板编码对应；未配置模板时降级为日志（见 ReportJobNotifier） |
 * | tempDir | 系统临时目录下 | Fesod 的临时文件落盘位置；导出大文件时必须挂在容量足够的盘上 |
 * | threadShardTimeoutSeconds | 1800 | 单片执行超时（秒），超时按失败处理，避免一片卡死拖住整轮调度 |
 *
 * @author buildcloud
 */
@Data
@Component
@ConfigurationProperties(prefix = "buildcloud.report")
public class ReportJobProperties {

    /**
     * 流式写 Excel 每批行数（同时是从数据源 RPC 每次拉取的行数）
     */
    private int batchSize = 5000;

    /**
     * 最大重试次数（**含首次执行**：3 表示首次 + 2 次重试）
     *
     * 口径特意写成"含首次"：{@code retry_count} 在抢占时 +1，所以第 1 次执行时它是 1；
     * 若按"重试次数"理解成"额外重试"，实现里就会出现 off-by-one，
     * 表现是"配置了 3 次却只跑了 2 次"或"跑了 4 次"。这里是唯一口径。
     */
    private int maxRetryCount = 3;

    /**
     * 单个分片最多分配的项目数
     *
     * 超过时该分片会继续处理下一轮项目（不影响正确性），这个值只用于控制单片耗时与文件大小。
     * 0 或负数表示不限制（用于压测时观察单片极限）。
     */
    private int shardProjectLimit = 200;

    /**
     * 僵尸任务回收阈值（分钟）：RUNNING 状态且 update_time 早于 now - 该值 → 置 FAILED
     */
    private int zombieMinutes = 30;

    /**
     * 站内信模板编码（system 模块 notify_template.code）
     */
    private String notifyTemplateCode = "report_export_done";

    /**
     * 单次调度最多处理的待执行任务数（防止一次调度把执行器压满）
     */
    private int schedulerBatchLimit = 20;

    /**
     * Excel 导出临时文件目录（Fesod 的 SXSSF 临时文件落在这里）
     *
     * 空 = 使用 `java.io.tmpdir`。生产上建议显式指向容量大的数据盘：一个百万行 xlsx
     * 的临时文件可以达到几百 MB，落在系统盘上会把系统盘写满（那会连带影响其他服务）。
     */
    private String tempDir = "";

    /**
     * 单片执行超时（秒）：超时按失败处理，避免一片卡住拖住整轮调度
     */
    private int shardTimeoutSeconds = 1800;

}
