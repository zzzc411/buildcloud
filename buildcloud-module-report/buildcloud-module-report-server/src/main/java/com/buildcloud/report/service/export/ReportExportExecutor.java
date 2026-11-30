package com.buildcloud.report.service.export;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.dal.mysql.job.ReportJobMapper;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import com.buildcloud.report.service.job.ReportJobNotifier;
import com.buildcloud.report.service.job.ReportJobService;
import com.buildcloud.report.service.job.ReportQueryParamsParser;
import com.buildcloud.report.service.job.bo.ReportJobProgress;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * 导出执行器（**单个分片**的一次完整执行：断点 → 流式写 → 上传 → 通知 → 状态迁移）
 *
 * ========== 一次执行的全过程（每个分片都走一遍） ==========
 *
 * <pre>
 *   ① 读任务 + 解析参数 + 校验状态（不是 RUNNING 就直接返回：幂等）
 *   ② 恢复断点 progress；本分片已完成 → 跳过（**重跑幂等**）
 *   ③ 标记本分片 RUNNING 并落库
 *   ④ 流式写本地临时文件（每批 batchSize，堆占用与总行数无关）
 *   ⑤ 上传对象存储 → 得到 URL
 *   ⑥ 回填 file_url + 总行数 → DONE
 *   ⑦ 站内信通知（失败只记日志，不影响 ⑥ 的结论）
 *   异常：置可重试失败（回 WAITING）或终态失败（FAILED）
 * </pre>
 *
 * ========== 关于"一个任务一个文件"还是"一个分片一个文件"（本 Phase 的选择与代价） ==========
 *
 * 分片是**并行**的，若每个分片各写一个文件，就必须再把 N 个文件合并成一个（下载体验差、
 * 合并又要一次全量 IO）。本 Phase 让**每个分片写自己的临时文件、各自上传**，
 * 因此一个任务在 N 片并行时会得到 N 个文件；任务表只有一列 {@code file_url}，
 * 保存的是**最后完成分片**的地址。真实的多文件清单需要改成 JSON 数组列，属于表结构变更。
 *
 * 诚实结论：**当前实现的"分片"保证的是"不重复、可断点"，不保证"一个任务一个文件"**。
 * 生产级做法见 design-async-report.md「分片与文件组织」：分片只负责"算"，由一个汇总步骤
 * 用 SXSSF 的 {@code appendRow} 把各片数据按序合并到大文件（或直接分片上传到 S3 的 multipart）。
 * 本 Phase 的单机默认 shardTotal=1，所以默认行为就是"一任务一文件"。
 *
 * @author buildcloud
 */
@Service
@Slf4j
public class ReportExportExecutor {

    @Resource
    private ReportJobService reportJobService;

    @Resource
    private ReportJobMapper reportJobMapper;

    @Resource
    private ReportQueryParamsParser reportQueryParamsParser;

    @Resource
    private RpcReportDataSourceFactory dataSourceFactory;

    @Resource
    private ReportExcelStreamWriter excelWriter;

    @Resource
    private ReportFileStorage fileStorage;

    @Resource
    private ReportJobNotifier notifier;

    @Resource
    private ReportJobProperties reportJobProperties;

    /**
     * 执行一个分片
     *
     * @param jobId      任务编号
     * @param shardIndex 分片号（0 基）
     * @param shardTotal 分片总数（≥1）
     * @return 执行结果（供 XXL-Job 上报日志；**不影响任务结论**）
     */
    public ShardResult executeShard(Long jobId, int shardIndex, int shardTotal) {
        // ① 读任务
        ReportJobDO job = reportJobService.getJob(jobId);
        if (job == null) {
            log.warn("[executeShard][任务不存在，跳过 jobId={}]", jobId);
            return ShardResult.skipped(shardIndex, shardTotal, "任务不存在");
        }
        if (!ReportJobStatusEnum.RUNNING.getStatus().equals(job.getStatus())) {
            // 幂等第一道闸：只有 RUNNING 才执行（重复调度 / 已被别人跑完）
            log.info("[executeShard][任务状态不是执行中（{}），跳过 jobId={} jobNo={}]",
                    job.getStatus(), jobId, job.getJobNo());
            return ShardResult.skipped(shardIndex, shardTotal, "状态非 RUNNING");
        }
        int safeTotal = Math.max(1, shardTotal);
        int safeIndex = shardIndex < 0 ? 0 : shardIndex;

        // ② 断点：本分片已完成 → 跳过（重跑幂等的核心）
        ReportJobProgress progress = ReportJobProgress.parse(job.getProgress());
        if (progress.shouldSkip(safeIndex)) {
            log.info("[executeShard][分片 {}/{} 已完成，跳过（断点续跑）jobId={} jobNo={}]",
                    safeIndex, safeTotal, jobId, job.getJobNo());
            return ShardResult.skipped(safeIndex, safeTotal, "该分片已完成");
        }

        ReportTypeEnum reportType = ReportTypeEnum.valueOf(job.getReportType());
        if (reportType == null) {
            reportJobService.failJob(jobId, "不支持的报表类型: " + job.getReportType(), false);
            return ShardResult.failed(safeIndex, safeTotal, "类型不支持");
        }

        // ③ 标记本片进行中并落库（崩溃后能从 progress 看出"卡在哪一片"）
        progress.markRunning(safeIndex, Collections.<Long>emptyList());
        reportJobService.saveProgress(jobId, progress, progress.totalDoneRows(), safeIndex, safeTotal);

        long begin = System.currentTimeMillis();
        File tempFile = null;
        try {
            // ④ 流式写
            ReportQueryParamsParser.ReportQueryParams params = reportQueryParamsParser.parse(job.getQueryParams());
            Long projectId = params.getProjectId();
            ReportDataSource dataSource = dataSourceFactory.get(reportType);
            tempFile = excelWriter.createTempFile();
            String sheetName = buildSheetName(reportType, job);
            ReportExcelStreamWriter.WriteResult writeResult =
                    excelWriter.write(dataSource, projectId, sheetName, tempFile);
            log.info("[executeShard][分片 {}/{} 流式写完成 jobNo={} rows={} bytes={} costMs={}]",
                    safeIndex, safeTotal, job.getJobNo(), writeResult.getRows(), writeResult.getBytes(),
                    System.currentTimeMillis() - begin);

            // ⑤ 上传
            String fileUrl = fileStorage.upload(job, tempFile);

            // ⑥ 置成功（CAS RUNNING → DONE；重复调用不会覆盖）
            progress.markDone(safeIndex, writeResult.getRows());
            int totalRows = progress.totalDoneRows();
            reportJobService.saveProgress(jobId, progress, totalRows, safeIndex, safeTotal);
            boolean done = reportJobService.finishJob(jobId, fileUrl, totalRows);

            // ⑦ 通知（旁路：不改变任务结论）
            if (done) {
                notifier.notifyDone(job, fileUrl, totalRows);
            }
            return ShardResult.success(safeIndex, safeTotal, writeResult.getRows(), fileUrl);
        } catch (Exception e) {
            String reason = buildFailReason(e);
            log.error("[executeShard][分片 {}/{} 导出失败 jobId={} jobNo={}]",
                    safeIndex, safeTotal, jobId, job.getJobNo(), e);
            progress.markFailed(safeIndex, 0);
            reportJobService.saveProgress(jobId, progress, progress.totalDoneRows(), safeIndex, safeTotal);
            reportJobService.failJob(jobId, reason, isRetryable(e));
            return ShardResult.failed(safeIndex, safeTotal, reason);
        } finally {
            // 临时文件一律删除（上传用的是 byte[]，已不需要本地文件）
            excelWriter.deleteQuietly(tempFile);
        }
    }

    /**
     * 判断异常是否可重试
     *
     * 口径（**可重试 = 换一次可能成功**）：
     * <ul>
     *   <li>数据源 RPC 失败 / 上传失败 / 写文件失败（磁盘/网络抖动）→ 可重试；</li>
     *   <li>参数不合法 / 类型不支持 → **不可重试**（重试一万次也一样）；</li>
     *   <li>其它未知异常 → 可重试（交给重试上限兜底，总比一次失败就放弃好）。</li>
     * </ul>
     *
     * @param e 异常
     * @return 是否可重试
     */
    static boolean isRetryable(Exception e) {
        if (e instanceof ServiceException) {
            ServiceException se = (ServiceException) e;
            int code = se.getCode() == null ? 0 : se.getCode();
            return code != ErrorCodeConstants.REPORT_JOB_QUERY_PARAMS_INVALID.getCode()
                    && code != ErrorCodeConstants.REPORT_JOB_TYPE_UNSUPPORTED.getCode()
                    && code != ErrorCodeConstants.REPORT_SUMMARY_PARAM_INVALID.getCode();
        }
        return true;
    }

    /**
     * 构造失败原因（错误码 + 消息 + 根因消息，截断交给 Service）
     *
     * @param e 异常
     * @return 原因文本
     */
    static String buildFailReason(Exception e) {
        String message = e instanceof ServiceException
                ? String.format("[%s]%s", ((ServiceException) e).getCode(), e.getMessage())
                : String.format("[%s]%s", e.getClass().getSimpleName(), StrUtil.nullToEmpty(e.getMessage()));
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root != e) {
            message = message + " / root: " + root.getMessage();
        }
        return message;
    }

    /**
     * 构造 sheet 名（Excel 限制 31 字符，且不能含 \ / ? * [ ] :）
     *
     * @param reportType 类型
     * @param job        任务
     * @return sheet 名
     */
    static String buildSheetName(ReportTypeEnum reportType, ReportJobDO job) {
        String name = reportType.getName() + "-" + job.getJobNo();
        name = name.replaceAll("[\\\\/?*\\[\\]:]", "_");
        return name.length() > 31 ? name.substring(0, 31) : name;
    }

    /**
     * 分片执行结果（供 XXL-Job 上报明文日志；**不参与状态机决策**）
     */
    public static class ShardResult {

        private final int shardIndex;

        private final int shardTotal;

        private final boolean success;

        private final boolean skipped;

        private final int rows;

        private final String message;

        private ShardResult(int shardIndex, int shardTotal, boolean success, boolean skipped,
                            int rows, String message) {
            this.shardIndex = shardIndex;
            this.shardTotal = shardTotal;
            this.success = success;
            this.skipped = skipped;
            this.rows = rows;
            this.message = message;
        }

        public static ShardResult success(int shardIndex, int shardTotal, int rows, String message) {
            return new ShardResult(shardIndex, shardTotal, true, false, rows, message);
        }

        public static ShardResult failed(int shardIndex, int shardTotal, String message) {
            return new ShardResult(shardIndex, shardTotal, false, false, 0, message);
        }

        public static ShardResult skipped(int shardIndex, int shardTotal, String message) {
            return new ShardResult(shardIndex, shardTotal, true, true, 0, message);
        }

        public int getShardIndex() {
            return shardIndex;
        }

        public int getShardTotal() {
            return shardTotal;
        }

        public boolean isSuccess() {
            return success;
        }

        public boolean isSkipped() {
            return skipped;
        }

        public int getRows() {
            return rows;
        }

        public String getMessage() {
            return message;
        }

        @Override
        public String toString() {
            return String.format("shard=%d/%d %s rows=%d %s",
                    shardIndex, shardTotal, skipped ? "SKIPPED" : (success ? "OK" : "FAILED"), rows, message);
        }
    }

}
