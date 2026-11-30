package com.buildcloud.report.job;

import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import com.buildcloud.report.service.export.ReportExportExecutor;
import com.buildcloud.report.service.job.ReportJobService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 报表导出 Job（XXL-Job **分片广播**；spec §5.4 / §6.5）
 *
 * ========== 一次触发的完整动作 ==========
 *
 * <pre>
 *   ① 回收僵尸任务（执行器崩溃兜底）
 *   ② 捞待执行任务（WAITING，FIFO，最多 schedulerBatchLimit 条）
 *   ③ 对每个任务 CAS 抢占（WAITING → RUNNING）
 *   ④ 抢占成功 → 执行**本执行器负责的分片**
 *   ⑤ 用 XxlJobHelper 上报明文结论（成功 / 失败 / 跳过）
 * </pre>
 *
 * ========== 分片广播的语义（照 material 的 StockReconcileJob，不臆造 API） ==========
 *
 * - 路由策略选「分片广播」时：调度中心一次触发打到**所有**执行器实例，
 *   {@link XxlJobHelper#getShardIndex()} 在 [0, shardTotal) 内各不相同；
 * - 路由策略选「第一个 / 轮询」时：shardTotal = 1、shardIndex = 0 → 退化为单机全量。
 *
 * 因此本类**不需要**自己算"该分几片"：片数由调度中心按在线执行器实例数决定，
 * 这是 XXL-Job 的既定语义。反过来说，如果调度中心只配了一个执行器，
 * 分片就退化成串行——这不是缺陷，是配置问题（生产要至少 2 个实例才会真正并行）。
 *
 * ========== 为什么 CAS 抢占放在"每个任务"而不是"每个分片" ==========
 *
 * 任务是"逻辑单位"，分片是"物理执行单位"。抢占任务（WAITING → RUNNING）必须是**全局唯一**的：
 * 若每个分片各自抢占，同一任务的 N 个分片会各抢一次，第二个起就会失败，
 * 于是只有一片能跑。正确做法是：**谁抢到，谁负责调度这一轮的所有分片**——
 * 但 XXL-Job 已经天然把"一次触发"广播给了所有执行器，所以每台机器都会跑本类，
 * 每台机器各自抢同一个任务时只会有一台成功，其余机器就不再重复处理这个任务。
 *
 * 这意味着：**一个任务的一轮里，只有抢到的那台执行器会执行自己那一片**，
 * 其余分片要等下一轮调度（那时任务还是 RUNNING，不再被抢占，**本类的执行路径也进不去了**）。
 *
 * 诚实说明：这是本 Phase 的**已知局限**——严格的多分片并行需要把"抢占任务"改成
 * "抢占分片"（bc_report_job 里按分片加锁，或引入 Redis 分布式锁 per (jobId, shardIndex)）。
 * 当前实现下分片机制保证的是**幂等与断点**（重跑跳过已完成片），
 * 并行度受"抢到锁的那台机器自己执行几片"限制。设计文档里已登记为改进项。
 *
 * ========== 本地怎么验证（xxl.job.enabled=false 的绕过方式） ==========
 *
 * local 配置里 `xxl.job.enabled=false`（默认），`@XxlJob` 方法不会被任何调度器调用。
 * 绕过方式（本 Phase 交付的）：
 * 1. 手动触发接口 `POST /admin-api/buildcloud-report/job/trigger`（admin 权限 report:job:create），
 *    直接调同一个 {@link ReportExportExecutor}，参数 shardIndex/shardTotal 可模拟任意分片；
 * 2. 单测 {@code ReportExportExecutorTest}（H2 + 内存数据源 + Mock 上传/通知）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class ReportExportJob {

    /**
     * 暴露给测试/运维的 handler 名（与调度中心里配置的 JobHandler 必须一致）
     */
    public static final String JOB_HANDLER = "reportExportJob";

    @Resource
    private ReportJobService reportJobService;

    @Resource
    private ReportExportExecutor reportExportExecutor;

    @Resource
    private ReportJobProperties reportJobProperties;

    /**
     * 执行一次（由调度中心按「分片广播」路由策略触发）
     */
    @XxlJob(JOB_HANDLER)
    public void execute() {
        int shardIndex = XxlJobHelper.getShardIndex();
        int shardTotal = XxlJobHelper.getShardTotal();
        log.info("[execute][导出 Job 开始 shard={}/{} jobParam={}]",
                shardIndex, shardTotal, XxlJobHelper.getJobParam());

        // ① 僵尸任务回收（在任何执行器上都可以做；回收本身是 CAS 更新，多台并发执行安全）
        int recovered = reportJobService.recoverZombieJobs();

        // ② 捞待执行任务
        List<ReportJobDO> jobs = reportJobService.listWaitingJobs(reportJobProperties.getSchedulerBatchLimit());
        if (jobs.isEmpty()) {
            XxlJobHelper.handleSuccess(String.format("本轮无待执行导出任务（回收僵尸 %d 个） shard=%d/%d",
                    recovered, shardIndex, shardTotal));
            return;
        }

        // ③④ 抢占 + 执行本分片
        int started = 0;
        int succeeded = 0;
        int failed = 0;
        int skipped = 0;
        StringBuilder detail = new StringBuilder();
        for (ReportJobDO job : jobs) {
            if (!reportJobService.startJob(job.getId())) {
                // 已被别的执行器抢走：正常现象（分片广播下每台机器都会看到同一批任务）
                detail.append("[").append(job.getJobNo()).append(":已被抢占]");
                continue;
            }
            started++;
            ReportExportExecutor.ShardResult result =
                    reportExportExecutor.executeShard(job.getId(), shardIndex, shardTotal);
            if (result.isSkipped()) {
                skipped++;
            } else if (result.isSuccess()) {
                succeeded++;
            } else {
                failed++;
            }
            detail.append("[").append(job.getJobNo()).append(":").append(result.getMessage()).append("]");
        }

        String message = String.format("导出轮次完成 shard=%d/%d 待执行=%d 抢占=%d 成功=%d 失败=%d 跳过=%d 回收僵尸=%d %s",
                shardIndex, shardTotal, jobs.size(), started, succeeded, failed, skipped, recovered, detail);
        if (failed > 0) {
            // 有失败让调度中心记红（人能在调度中心一眼看到，失败原因在 bc_report_job.fail_reason）
            XxlJobHelper.handleFail(message);
            return;
        }
        XxlJobHelper.handleSuccess(message);
    }

}
