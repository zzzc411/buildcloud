package com.buildcloud.report.controller.admin.job.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

import static cn.iocoder.yudao.framework.common.util.date.DateUtils.FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND;

/**
 * 管理后台 - 导出任务 Response VO
 *
 * ========== 为什么把 progress 原文透出 ==========
 *
 * 前端"导出中心"要显示"3/4 片已完成"这类进度。progress 是 {@code {"0":{"state":2,"rows":1000}}}
 * 的 JSON，本可以在这里解析成结构化字段，但**故意不解析**：
 * <ol>
 *   <li>它是排障用信息，结构会随实现演进（例如将来加 checkpoint 位置）；</li>
 *   <li>解析失败时（历史脏数据）会让整个列表接口 500 —— 一个进度字段不该有这种权力。</li>
 * </ol>
 * 前端按需读取、读不到就不显示进度条，是最稳的降级。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 导出任务 Response VO")
@Data
public class ReportJobRespVO {

    @Schema(description = "任务编号", requiredMode = Schema.RequiredMode.REQUIRED, example = "1")
    private Long id;

    @Schema(description = "任务号（对外业务键）", requiredMode = Schema.RequiredMode.REQUIRED,
            example = "PC20261130213000A1B2C3")
    private String jobNo;

    @Schema(description = "报表类型：1-项目成本明细 2-材料消耗明细 3-收付款明细",
            requiredMode = Schema.RequiredMode.REQUIRED, example = "1")
    private Integer reportType;

    @Schema(description = "报表类型名称", example = "项目成本明细")
    private String reportTypeName;

    @Schema(description = "查询参数（JSON）", example = "{\"projectId\":1}")
    private String queryParams;

    @Schema(description = "状态：0-待执行 1-执行中 2-成功 3-失败", requiredMode = Schema.RequiredMode.REQUIRED,
            example = "2")
    private Integer status;

    @Schema(description = "状态名称", example = "成功")
    private String statusName;

    @Schema(description = "文件下载地址（成功后才有值）")
    private String fileUrl;

    @Schema(description = "失败原因（失败时才有值）")
    private String failReason;

    @Schema(description = "导出行数", example = "100000")
    private Integer totalRows;

    @Schema(description = "已重试次数", example = "0")
    private Integer retryCount;

    @Schema(description = "分片进度 JSON", example = "{\"0\":{\"state\":2,\"rows\":50000}}")
    private String progress;

    @Schema(description = "创建时间", requiredMode = Schema.RequiredMode.REQUIRED)
    @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND)
    private LocalDateTime createTime;

}
