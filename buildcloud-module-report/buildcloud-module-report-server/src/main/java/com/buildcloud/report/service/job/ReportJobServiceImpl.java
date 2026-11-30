package com.buildcloud.report.service.job;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.framework.tenant.core.util.TenantUtils;
import com.buildcloud.report.controller.admin.job.vo.ReportJobCreateReqVO;
import com.buildcloud.report.controller.admin.job.vo.ReportJobPageReqVO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.dal.mysql.job.ReportJobMapper;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import com.buildcloud.report.service.job.bo.ReportJobProgress;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 报表导出任务 Service 实现（状态机 + 断点，plan-w6 Phase 3）
 *
 * ========== 三条贯穿全类的设计决定（先读这段再看方法） ==========
 *
 * 1. **状态迁移只走 CAS SQL**（{@link ReportJobMapper#casToRunning} 等）。
 *    原因见 Mapper 类注释：无条件 update 会让两个执行器同时"抢到"同一个任务，
 *    各自生成一份文件、各自回填 URL，且不报错。
 * 2. **Scheduler / Service 之间不共享事务**：一个任务的状态推进要跨越"调 RPC → 写文件 → 上传"
 *    这些**秒级到分钟级**的操作，绝不能包在一个数据库事务里（会长时间占用连接与行锁，
 *    并且外层事务回滚会把"文件已上传"变成"库里没有记录"的孤儿文件）。
 *    所以每条状态迁移都是一个独立的短事务（Mapper 单条 UPDATE 自身即原子）。
 * 3. **重试计数在抢占时 +1**，阈值口径是"含首次执行"（{@link ReportJobProperties#getMaxRetryCount()}）。
 *
 * ========== failJob 的分支为什么必须三选一 ==========
 *
 * | 情形 | 迁移 | 理由 |
 * | --- | --- | --- |
 * | retryCount >= maxRetryCount | → FAILED | 次数用尽，再自动重试只是放大告警 |
 * | retryable = false | → FAILED | 参数非法/类型不支持这类错误重试一万次也一样 |
 * | 其余 | → WAITING | 依赖（数据源 / 对象存储）临时故障，下一轮自然重跑 |
 *
 * 三种情况分别有单测。**混成一个 FAILED** 会把"依赖临时抖动"升级成"需要人介入"，
 * 也会让"重试从未生效"这类缺陷无法被测试发现。
 *
 * @author buildcloud
 */
@Service
@Validated
@Slf4j
public class ReportJobServiceImpl implements ReportJobService {

    /**
     * 失败原因落库最大长度（与 DDL 的 varchar(512) 对齐）
     *
     * 截断而不是抛异常：失败原因只是排障信息，不应因为它太长而让"置失败"这个动作本身失败
     * （那会让任务永久停在 RUNNING）。
     */
    static final int FAIL_REASON_MAX_LENGTH = 512;

    @Resource
    private ReportJobMapper reportJobMapper;

    @Resource
    private ReportJobProperties reportJobProperties;

    @Resource
    private ReportQueryParamsParser reportQueryParamsParser;

    // ========== 建任务 ==========

    @Override
    public Long createJob(ReportJobCreateReqVO reqVO, Long requestUserId) {
        ReportTypeEnum reportType = ReportTypeEnum.valueOf(reqVO.getReportType());
        if (reportType == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_TYPE_UNSUPPORTED);
        }
        // 解析即校验：非法 JSON / 时间倒挂都在这里抛错（1-103-010-003 / 1-103-040-000）
        ReportQueryParamsParser.ReportQueryParams params = reportQueryParamsParser.parse(reqVO.getQueryParams());
        String paramsHash = reportQueryParamsParser.hash(reportType, params);

        // 去重（短窗口）：同一用户同口径的 WAITING 任务在 60 秒内直接复用。
        // 只查 WAITING 不查 RUNNING/DONE：DONE 复用会让用户以为"重新导了一次"（其实拿到旧文件），
        // RUNNING 复用则会让用户等一个已经开始的任务——那是好事，但需要额外解释，本期不做。
        ReportJobDO existing = reportJobMapper.selectLatestByUserAndParams(requestUserId,
                reportType.getReportType(), paramsHash, ReportJobStatusEnum.WAITING.getStatus());
        if (existing != null && existing.getCreateTime() != null
                && existing.getCreateTime().isAfter(LocalDateTime.now().minusSeconds(60))) {
            log.info("[createJob][命中 60 秒内同口径待执行任务，直接复用 jobId={} jobNo={}]",
                    existing.getId(), existing.getJobNo());
            return existing.getId();
        }

        ReportJobDO job = ReportJobDO.builder()
                .jobNo(generateUniqueJobNo(reportType))
                .reportType(reportType.getReportType())
                .queryParams(StrUtil.blankToDefault(reqVO.getQueryParams(), "{}"))
                .status(ReportJobStatusEnum.WAITING.getStatus())
                .totalRows(0)
                .retryCount(0)
                .shardIndex(0)
                .shardTotal(1)
                .paramsHash(paramsHash)
                .requestUserId(requestUserId == null ? 0L : requestUserId)
                .build();
        job.setCreator(String.valueOf(requestUserId == null ? 0L : requestUserId));
        reportJobMapper.insert(job);
        log.info("[createJob][建导出任务成功 jobId={} jobNo={} reportType={} userId={}]",
                job.getId(), job.getJobNo(), reportType.getName(), requestUserId);
        return job.getId();
    }

    /**
     * 生成任务号（唯一索引兜底重试）
     *
     * 理论上 6 位 Base32 随机段碰撞概率极低，但唯一索引撞了就会抛 DuplicateKeyException，
     * 让用户看到 500。这里做 3 次重试：极小概率事件不该变成用户可见的错误。
     *
     * @param reportType 报表类型
     * @return 未被占用的任务号
     */
    private String generateUniqueJobNo(ReportTypeEnum reportType) {
        for (int i = 0; i < 3; i++) {
            String jobNo = ReportJobNoGenerator.generate(reportType);
            if (reportJobMapper.selectByJobNo(jobNo) == null) {
                return jobNo;
            }
            log.warn("[generateUniqueJobNo][任务号碰撞，重试 jobNo={}]", jobNo);
        }
        // 三次都撞（几乎不可能）：用时间戳 + 随机段兜底，保证插入成功而不是让用户重试
        return ReportJobNoGenerator.generate(reportType);
    }

    // ========== 查询 ==========

    @Override
    public ReportJobDO getJobByJobNo(String jobNo) {
        ReportJobDO job = reportJobMapper.selectByJobNo(jobNo);
        if (job == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_NOT_EXISTS);
        }
        return job;
    }

    @Override
    public ReportJobDO getJob(Long id) {
        return id == null ? null : reportJobMapper.selectById(id);
    }

    @Override
    public PageResult<ReportJobDO> getJobPage(ReportJobPageReqVO reqVO, Long requestUserId) {
        return reportJobMapper.selectPage(reqVO, requestUserId);
    }

    // ========== 状态机 ==========

    @Override
    public boolean startJob(Long jobId) {
        int affected = reportJobMapper.casToRunning(jobId);
        if (affected == 0) {
            log.info("[startJob][抢占失败（已被其它执行器抢占或状态不允许）jobId={}]", jobId);
            return false;
        }
        log.info("[startJob][抢占成功 jobId={}]", jobId);
        return true;
    }

    @Override
    public boolean finishJob(Long jobId, String fileUrl, int totalRows) {
        int affected = reportJobMapper.casToDone(jobId, fileUrl, totalRows);
        if (affected == 0) {
            // 幂等语义：已经 DONE 的任务重复调用只会走到这里，不重复写文件、不覆盖 URL
            log.warn("[finishJob][置成功失败（状态已不是 RUNNING，可能是重复调用）jobId={}]", jobId);
            return false;
        }
        log.info("[finishJob][任务完成 jobId={} totalRows={} fileUrl={}]", jobId, totalRows, fileUrl);
        return true;
    }

    @Override
    public int failJob(Long jobId, String reason, boolean retryable) {
        ReportJobDO job = reportJobMapper.selectById(jobId);
        if (job == null) {
            log.warn("[failJob][任务不存在，忽略 jobId={}]", jobId);
            return -1;
        }
        String truncated = truncate(reason);
        // 口径：retryCount 在抢占时已 +1，所以"已执行次数 = retryCount"，
        // "还可以再自动跑的次数 = maxRetryCount - retryCount"
        int retryCount = job.getRetryCount() == null ? 0 : job.getRetryCount();
        boolean exhausted = retryCount >= reportJobProperties.getMaxRetryCount();
        if (!retryable || exhausted) {
            int affected = reportJobMapper.casToFailed(jobId, exhausted && retryable
                    ? truncated + "（重试 " + retryCount + " 次均已失败，达到上限 "
                    + reportJobProperties.getMaxRetryCount() + "）"
                    : truncated);
            if (affected == 0) {
                log.warn("[failJob][置 FAILED 未生效（状态不是 RUNNING）jobId={}]", jobId);
                return -1;
            }
            log.error("[failJob][任务终态失败 jobId={} retryCount={} exhausted={} retryable={} reason={}]",
                    jobId, retryCount, exhausted, retryable, truncated);
            return ReportJobStatusEnum.FAILED.getStatus();
        }
        int affected = reportJobMapper.casBackToWaiting(jobId, truncated);
        if (affected == 0) {
            log.warn("[failJob][回退 WAITING 未生效（状态不是 RUNNING）jobId={}]", jobId);
            return -1;
        }
        log.warn("[failJob][可重试失败，已回退待执行 jobId={} retryCount={}/{} reason={}]",
                jobId, retryCount, reportJobProperties.getMaxRetryCount(), truncated);
        return ReportJobStatusEnum.WAITING.getStatus();
    }

    @Override
    public void saveProgress(Long jobId, ReportJobProgress progress, int totalRows, int shardIndex, int shardTotal) {
        if (progress == null) {
            return;
        }
        try {
            reportJobMapper.updateProgress(jobId, progress.toJson(), totalRows, shardIndex, shardTotal);
        } catch (Exception e) {
            // 进度是派生数据：写失败只记日志，绝不让它把整次导出变成失败
            // （否则一个"统计字段"能把有效产出废掉）
            log.warn("[saveProgress][写进度失败（不影响任务结论）jobId={} totalRows={}]", jobId, totalRows, e);
        }
    }

    @Override
    public boolean retryJob(Long jobId) {
        ReportJobDO job = reportJobMapper.selectById(jobId);
        if (job == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_NOT_EXISTS);
        }
        // 跨租户保护（理由见接口注释）：无 tenant-id 头时多租户插件不加条件，
        // 直接用 id 更新会改到别的租户的任务。这里按"当前上下文租户"比对。
        Long currentTenantId = TenantContextHolder.getTenantId();
        Long expectTenantId = currentTenantId == null ? TenantUtils.GLOBAL_TENANT_ID : currentTenantId;
        if (job.getTenantId() != null && !job.getTenantId().equals(expectTenantId)) {
            log.warn("[retryJob][拒绝跨租户重试 jobId={} jobTenant={} currentTenant={}]",
                    jobId, job.getTenantId(), expectTenantId);
            // 与"任务不存在"同一口径返回：不向调用方泄露"存在但属于别人"
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_NOT_EXISTS);
        }
        if (!ReportJobStatusEnum.FAILED.getStatus().equals(job.getStatus())) {
            // 只有 FAILED 能人工重试：DONE 重试会换掉用户已下载的文件，RUNNING/WAITING 重试无意义
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_STATUS_ILLEGAL);
        }
        // 清空进度 + 重试计数归零：这是"重新开始"，不是"续跑"（理由见接口注释）。
        // 必须走显式 SQL：updateById 会忽略 null 字段（FieldStrategy.NOT_NULL），
        // setProgress(null) 不会生成 SET progress = NULL，断点会残留（本 Phase 单测实证）。
        int affected = reportJobMapper.casRetryToWaiting(jobId);
        if (affected == 0) {
            // 并发重试：另一个人已经把它推回 WAITING 了，对调用方而言结果同样是"已重试"
            log.info("[retryJob][CAS 未生效（并发重试或状态已变）jobId={}]", jobId);
        }
        log.info("[retryJob][人工重试，进度与重试次数已清零 jobId={} jobNo={} affected={}]",
                jobId, job.getJobNo(), affected);
        return true;
    }

    @Override
    public int recoverZombieJobs() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(reportJobProperties.getZombieMinutes());
        String reason = "执行器心跳超时（" + reportJobProperties.getZombieMinutes()
                + " 分钟无进度更新），判定执行器异常退出；请人工重新发起";
        int recovered = reportJobMapper.recoverZombieJobs(deadline, reason, 100);
        if (recovered > 0) {
            log.error("[recoverZombieJobs][回收僵尸导出任务 {} 条 deadline={}]", recovered, deadline);
        }
        return recovered;
    }

    @Override
    public List<ReportJobDO> listWaitingJobs(int limit) {
        return reportJobMapper.selectListByStatus(ReportJobStatusEnum.WAITING, Math.max(1, limit));
    }

    /**
     * 截断失败原因到 DDL 长度
     *
     * @param reason 原始原因
     * @return 截断后的原因
     */
    static String truncate(String reason) {
        if (reason == null) {
            return "未知错误";
        }
        return reason.length() <= FAIL_REASON_MAX_LENGTH
                ? reason : reason.substring(0, FAIL_REASON_MAX_LENGTH - 3) + "...";
    }

}
