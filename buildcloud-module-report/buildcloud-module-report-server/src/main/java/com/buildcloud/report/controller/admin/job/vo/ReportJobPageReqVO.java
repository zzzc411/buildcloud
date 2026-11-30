package com.buildcloud.report.controller.admin.job.vo;

import cn.iocoder.yudao.framework.common.pojo.PageParam;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

import static cn.iocoder.yudao.framework.common.util.date.DateUtils.FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND;

/**
 * 管理后台 - 导出任务分页 Request VO
 *
 * 检索维度对齐 bc_report_job 的索引（15-report-job.sql）：
 * - status → idx_status_create（调度器主路径，管理端也用它筛"失败的任务"）；
 * - jobNo → uk_job_no（精确查单，前端复制任务号来查）；
 * - createTime → idx_tenant_user_create 的第三列（"我的导出"列表的主路径）。
 *
 * 注意**没有 requestUserId 字段**：管理端只看自己的任务（由 Service 用当前登录用户强制过滤），
 * 若开放该字段，任何有查询权限的人都能翻别人的导出记录——导出记录本身就是敏感信息
 * （从"谁导了哪类数据"能推断业务动向）。需要管理员视角时另起接口并配独立权限。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 导出任务分页 Request VO")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class ReportJobPageReqVO extends PageParam {

    @Schema(description = "任务号（精确匹配）", example = "PC20261130213000A1B2C3")
    private String jobNo;

    @Schema(description = "报表类型：1-项目成本明细 2-材料消耗明细 3-收付款明细", example = "1")
    private Integer reportType;

    @Schema(description = "状态：0-待执行 1-执行中 2-成功 3-失败", example = "2")
    private Integer status;

    @Schema(description = "创建时间区间左端")
    @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND)
    private LocalDateTime beginTime;

    @Schema(description = "创建时间区间右端")
    @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND)
    private LocalDateTime endTime;

}
