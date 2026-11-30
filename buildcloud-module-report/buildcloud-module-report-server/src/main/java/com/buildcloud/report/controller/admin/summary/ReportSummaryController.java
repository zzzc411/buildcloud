package com.buildcloud.report.controller.admin.summary;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.report.controller.admin.summary.vo.DashboardRespVO;
import com.buildcloud.report.controller.admin.summary.vo.MaterialConsumeSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.PaymentSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.ProjectCostSummaryRespVO;
import com.buildcloud.report.service.summary.ReportSummaryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;
import static cn.iocoder.yudao.framework.common.util.date.DateUtils.FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND;

/**
 * 管理后台 - 报表汇总与看板
 *
 * URL 段遵循 AGENTS **R-9**：首段 = 服务标识 {@code buildcloud-report}，第二段 = 域 {@code summary}；
 * 经框架 adminApi 前缀（`**.controller.admin.**` → `/admin-api`）对外暴露：
 * <pre>
 *   http://127.0.0.1:48080/admin-api/buildcloud-report/summary/project-cost     （经网关）
 *   http://127.0.0.1:48086/admin-api/buildcloud-report/summary/project-cost     （直连）
 * </pre>
 * 写错首段（例如直接写成 {@code /summary/...}）会"直连通、经网关 404"，
 * 这就是 R-9 存在的原因——对照基座 {@code /system/dict-type} 的形态。
 *
 * ========== 为什么查询参数用 @RequestParam 而不是 @RequestBody VO ==========
 *
 * 汇总接口是**幂等只读**的，用 GET + 查询参数才有 HTTP 语义（可缓存、可收藏、可直接在浏览器试）。
 * 参数只有 5 个（项目/物料/类型/起止时间），用 {@code @RequestParam(required = false)} 比
 * 定义一个只用一次的 VO 更直接。时间格式统一为 {@code yyyy-MM-dd HH:mm:ss}（基座 DateUtils 常量）。
 *
 * ========== 权限 ==========
 *
 * 沿用报表域菜单权限 {@code report:summary:query}（菜单 SQL 由报表域统一维护；
 * 与 material 的 {@code material:stock:query} 同构）。**不要**在这里放开 permitAll：
 * 汇总数字是经营数据，比单条明细更敏感。
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - 报表汇总与看板")
@RestController
@RequestMapping("/buildcloud-report/summary")
@Validated
public class ReportSummaryController {

    /**
     * 查询服务（三类汇总 + 看板）
     */
    @Resource
    private ReportSummaryService reportSummaryService;

    @GetMapping("/project-cost")
    @Operation(summary = "项目成本汇总", description = "总额 + 按成本类型 + 按项目；数据来自 project 服务（RPC，不直连库）")
    @Parameter(name = "projectId", description = "项目编号（不传 = 全部项目）", example = "1")
    @Parameter(name = "beginTime", description = "开始时间 yyyy-MM-dd HH:mm:ss")
    @Parameter(name = "endTime", description = "结束时间 yyyy-MM-dd HH:mm:ss")
    @PreAuthorize("@ss.hasPermission('report:summary:query')")
    public CommonResult<ProjectCostSummaryRespVO> getProjectCostSummary(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "beginTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime beginTime,
            @RequestParam(value = "endTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime endTime) {
        ReportSummaryService.SummaryQuery query = new ReportSummaryService.SummaryQuery();
        query.setProjectId(projectId);
        query.setBeginTime(beginTime);
        query.setEndTime(endTime);
        return success(reportSummaryService.summaryProjectCost(query));
    }

    @GetMapping("/material-consume")
    @Operation(summary = "材料消耗汇总", description = "扣减总量 / 冲回量 / 净消耗 + 按物料 + 按项目；数据来自 material 服务（RPC）")
    @Parameter(name = "projectId", description = "项目编号（不传 = 全部项目）", example = "1")
    @Parameter(name = "materialId", description = "物料编号（不传 = 全部物料）", example = "1")
    @Parameter(name = "beginTime", description = "开始时间 yyyy-MM-dd HH:mm:ss")
    @Parameter(name = "endTime", description = "结束时间 yyyy-MM-dd HH:mm:ss")
    @PreAuthorize("@ss.hasPermission('report:summary:query')")
    public CommonResult<MaterialConsumeSummaryRespVO> getMaterialConsumeSummary(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "materialId", required = false) Long materialId,
            @RequestParam(value = "beginTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime beginTime,
            @RequestParam(value = "endTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime endTime) {
        ReportSummaryService.SummaryQuery query = new ReportSummaryService.SummaryQuery();
        query.setProjectId(projectId);
        query.setMaterialId(materialId);
        query.setBeginTime(beginTime);
        query.setEndTime(endTime);
        return success(reportSummaryService.summaryMaterialConsume(query));
    }

    @GetMapping("/payment")
    @Operation(summary = "收付款汇总", description = "收款 / 付款 / 净流入 + 按项目；数据来自 project 服务（RPC）")
    @Parameter(name = "projectId", description = "项目编号（不传 = 全部项目）", example = "1")
    @Parameter(name = "bizType", description = "收付类型：1-收款 2-付款（不传 = 全部）", example = "1")
    @Parameter(name = "beginTime", description = "开始时间 yyyy-MM-dd HH:mm:ss")
    @Parameter(name = "endTime", description = "结束时间 yyyy-MM-dd HH:mm:ss")
    @PreAuthorize("@ss.hasPermission('report:summary:query')")
    public CommonResult<PaymentSummaryRespVO> getPaymentSummary(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "bizType", required = false) Integer bizType,
            @RequestParam(value = "beginTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime beginTime,
            @RequestParam(value = "endTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime endTime) {
        ReportSummaryService.SummaryQuery query = new ReportSummaryService.SummaryQuery();
        query.setProjectId(projectId);
        query.setBizType(bizType);
        query.setBeginTime(beginTime);
        query.setEndTime(endTime);
        return success(reportSummaryService.summaryPayment(query));
    }

    @GetMapping("/dashboard")
    @Operation(summary = "报表看板聚合", description = "一次返回三类汇总 + 关键指标（同一快照，保证互相自洽）")
    @Parameter(name = "projectId", description = "项目编号（不传 = 全部项目）", example = "1")
    @Parameter(name = "beginTime", description = "开始时间 yyyy-MM-dd HH:mm:ss")
    @Parameter(name = "endTime", description = "结束时间 yyyy-MM-dd HH:mm:ss")
    @PreAuthorize("@ss.hasPermission('report:summary:query')")
    public CommonResult<DashboardRespVO> getDashboard(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "beginTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime beginTime,
            @RequestParam(value = "endTime", required = false)
            @DateTimeFormat(pattern = FORMAT_YEAR_MONTH_DAY_HOUR_MINUTE_SECOND) LocalDateTime endTime) {
        ReportSummaryService.SummaryQuery query = new ReportSummaryService.SummaryQuery();
        query.setProjectId(projectId);
        query.setBeginTime(beginTime);
        query.setEndTime(endTime);
        return success(reportSummaryService.dashboard(query));
    }

}
