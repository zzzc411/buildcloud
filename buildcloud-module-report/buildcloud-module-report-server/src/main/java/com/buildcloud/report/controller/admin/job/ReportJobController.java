package com.buildcloud.report.controller.admin.job;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import com.buildcloud.report.controller.admin.job.vo.ReportJobCreateReqVO;
import com.buildcloud.report.controller.admin.job.vo.ReportJobPageReqVO;
import com.buildcloud.report.controller.admin.job.vo.ReportJobRespVO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.service.export.ReportExportExecutor;
import com.buildcloud.report.service.job.ReportJobService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 管理后台 - 报表导出任务（异步导出的入口；spec §5.4）
 *
 * URL 段遵循 **R-9**：{@code /buildcloud-report/job/**}，经 adminApi 前缀对外：
 * {@code /admin-api/buildcloud-report/job/page}。
 *
 * ========== 接口清单与设计取舍 ==========
 *
 * <pre>
 * POST /create    建任务（WAITING）→ 返回 jobId；真正执行交给 XXL-Job
 * GET  /page      我的导出列表（强制按当前用户过滤）
 * GET  /get       按**任务号**查详情（任务号不可枚举，见 ReportJobNoGenerator）
 * POST /retry     失败任务人工重试（FAILED → WAITING，清空断点）
 * POST /trigger   本地/运维手动触发一次分片执行（**XXL-Job 未启用时的验证入口**）
 * </pre>
 *
 * ========== 为什么 create 不直接执行 ==========
 *
 * 直接执行会让 HTTP 请求挂住几分钟（大数据量）→ 网关超时 → 用户看到 504 但任务其实跑完了，
 * 于是他会再点一次，生成第二份文件。异步的**全部意义**就是把这个等待挪出请求线程。
 * 所以 create 只落库 WAITING 就返回（毫秒级）。
 *
 * ========== `trigger` 的定位（如实说明） ==========
 *
 * local 环境 {@code xxl.job.enabled=false}，`@XxlJob` 方法不会被调度中心调用。
 * 为了能"命令化验收"（AGENTS §6.10：验收标准要写成可执行命令），
 * 这里提供一个**受权限保护**的手动触发入口：直接调同一个执行器，可指定分片号。
 * 生产上应关掉它（或只给运维角色），避免和调度中心的并发调度混在一起
 * ——执行器本身有 CAS 抢占与分片断点，混在一起也**不会重复导出**，但会让排障时的时序变复杂。
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - 报表导出任务")
@RestController
@RequestMapping("/buildcloud-report/job")
@Validated
public class ReportJobController {

    @Resource
    private ReportJobService reportJobService;

    @Resource
    private ReportExportExecutor reportExportExecutor;

    @PostMapping("/create")
    @Operation(summary = "创建导出任务", description = "只落库（状态 0-待执行），由 XXL-Job 分片广播异步执行；60 秒内同口径重复提交会复用同一任务")
    @PreAuthorize("@ss.hasPermission('report:job:create')")
    public CommonResult<Long> createJob(@Valid @RequestBody ReportJobCreateReqVO reqVO) {
        return success(reportJobService.createJob(reqVO, SecurityFrameworkUtils.getLoginUserId()));
    }

    @GetMapping("/page")
    @Operation(summary = "获得我的导出任务分页", description = "只返回当前登录用户的任务")
    @PreAuthorize("@ss.hasPermission('report:job:query')")
    public CommonResult<PageResult<ReportJobRespVO>> getJobPage(@Valid ReportJobPageReqVO pageReqVO) {
        PageResult<ReportJobDO> page = reportJobService.getJobPage(pageReqVO,
                SecurityFrameworkUtils.getLoginUserId());
        List<ReportJobRespVO> list = new ArrayList<>(page.getList().size());
        for (ReportJobDO job : page.getList()) {
            list.add(buildRespVO(job));
        }
        return success(new PageResult<>(list, page.getTotal()));
    }

    @GetMapping("/get")
    @Operation(summary = "获得导出任务详情", description = "按任务号查询（任务号含随机段，不可枚举）")
    @Parameter(name = "jobNo", description = "任务号", required = true, example = "PC20261130213000A1B2C3")
    @PreAuthorize("@ss.hasPermission('report:job:query')")
    public CommonResult<ReportJobRespVO> getJob(@RequestParam("jobNo") String jobNo) {
        return success(buildRespVO(reportJobService.getJobByJobNo(jobNo)));
    }

    @PostMapping("/retry")
    @Operation(summary = "重试失败的导出任务", description = "只有失败(3)可重试；重试会清空分片断点与重试计数（数据可能已变，需整份重导）")
    @Parameter(name = "id", description = "任务编号", required = true, example = "1")
    @PreAuthorize("@ss.hasPermission('report:job:create')")
    public CommonResult<Boolean> retryJob(@RequestParam("id") Long id) {
        return success(reportJobService.retryJob(id));
    }

    @PostMapping("/trigger")
    @Operation(summary = "手动触发一次分片执行（运维/本地验证用）",
            description = "XXL-Job 未启用（xxl.job.enabled=false）时的等价入口：先 CAS 抢占再执行指定分片；"
                    + "执行器自带幂等与断点，重复触发不会重复导出")
    @Parameter(name = "id", description = "任务编号", required = true, example = "1")
    @Parameter(name = "shardIndex", description = "分片号（0 基，默认 0）", example = "0")
    @Parameter(name = "shardTotal", description = "分片总数（默认 1 = 单机全量）", example = "1")
    @PreAuthorize("@ss.hasPermission('report:job:create')")
    public CommonResult<String> triggerJob(@RequestParam("id") Long id,
                                           @RequestParam(value = "shardIndex", required = false,
                                                   defaultValue = "0") Integer shardIndex,
                                           @RequestParam(value = "shardTotal", required = false,
                                                   defaultValue = "1") Integer shardTotal) {
        boolean started = reportJobService.startJob(id);
        if (!started) {
            // 不是错误：说明已被调度器/其它执行器抢占或已是终态（幂等语义），如实返回给调用方
            return success("未抢占到任务（已被执行或状态不是待执行），本次未执行");
        }
        ReportExportExecutor.ShardResult result = reportExportExecutor.executeShard(id, shardIndex, shardTotal);
        // 返回执行结果的明文（调度中心/运维能直接看到"哪一片、多少行、成功还是失败"），
        // 而不是简单的 true —— 这与 XXL-Job 里 XxlJobHelper.handleSuccess(message) 的口径一致
        return success(result.toString());
    }

    /**
     * DO → VO
     *
     * 手写映射而不是 {@code BeanUtils.toBean}：需要额外翻译两个枚举名（reportTypeName / statusName），
     * 而 BeanUtils 只能同名字段拷贝。两个文件加起来的代码量不值得引一个"半自动"的转换。
     *
     * @param job 任务
     * @return VO
     */
    static ReportJobRespVO buildRespVO(ReportJobDO job) {
        if (job == null) {
            return null;
        }
        ReportJobRespVO vo = new ReportJobRespVO();
        vo.setId(job.getId());
        vo.setJobNo(job.getJobNo());
        vo.setReportType(job.getReportType());
        ReportTypeEnum reportType = ReportTypeEnum.valueOf(job.getReportType());
        vo.setReportTypeName(reportType == null ? null : reportType.getName());
        vo.setQueryParams(job.getQueryParams());
        vo.setStatus(job.getStatus());
        ReportJobStatusEnum status = ReportJobStatusEnum.valueOf(job.getStatus());
        vo.setStatusName(status == null ? null : status.getName());
        vo.setFileUrl(job.getFileUrl());
        vo.setFailReason(job.getFailReason());
        vo.setTotalRows(job.getTotalRows());
        vo.setRetryCount(job.getRetryCount());
        vo.setProgress(job.getProgress());
        vo.setCreateTime(job.getCreateTime());
        return vo;
    }

}
