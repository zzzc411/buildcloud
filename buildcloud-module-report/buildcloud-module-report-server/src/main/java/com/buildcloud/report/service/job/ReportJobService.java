package com.buildcloud.report.service.job;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.buildcloud.report.controller.admin.job.vo.ReportJobCreateReqVO;
import com.buildcloud.report.controller.admin.job.vo.ReportJobPageReqVO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.service.job.bo.ReportJobProgress;

/**
 * 报表导出任务 Service（状态机 + 断点推进；spec v1.2 §5.4）
 *
 * ========== 状态机契约（实现必须保证，单测逐条钉住） ==========
 *
 * <pre>
 *   createJob   → WAITING（0）
 *   startJob    → WAITING(0) ─CAS→ RUNNING(1)（retry_count + 1）；已被抢走返回 false
 *   finishJob   → RUNNING(1) ─CAS→ DONE(2)（回填 file_url / total_rows）
 *   failJob     → RUNNING(1) ─CAS→ WAITING(0)（还可重试）| FAILED(3)（不可重试或次数耗尽）
 *   retryJob    → FAILED(3)  ──► WAITING(0)（人工重试，**清空分片进度**）
 *   recoverZombie → RUNNING(1) ──► FAILED(3)（心跳超时，执行器崩溃兜底）
 * </pre>
 *
 * **幂等**：同一 jobId 重复 {@link #finishJob} 只生效一次（CAS 从 RUNNING 出发，
 * 第二次影响 0 行）；已 DONE 的任务再被抢占返回 false，不会重复生成文件。
 *
 * @author buildcloud
 */
public interface ReportJobService {

    /**
     * 建任务（状态 WAITING）
     *
     * 去重规则：同一用户 + 同类型 + 同参数，若存在 60 秒内创建的 WAITING 任务，直接返回它
     * （避免用户连点两次出现两份一样的导出）。
     *
     * @param reqVO          创建请求
     * @param requestUserId  发起人（站内信通知对象）
     * @return 任务编号（主键）
     */
    Long createJob(ReportJobCreateReqVO reqVO, Long requestUserId);

    /**
     * 按任务号查询任务（对外接口用；不存在抛 1-103-010-000）
     *
     * @param jobNo 任务号
     * @return 任务
     */
    ReportJobDO getJobByJobNo(String jobNo);

    /**
     * 按主键查询任务（不存在返回 null；执行器用）
     *
     * @param id 任务编号
     * @return 任务
     */
    ReportJobDO getJob(Long id);

    /**
     * 管理端分页（强制按当前用户过滤，见 {@code ReportJobPageReqVO} 类注释）
     *
     * @param reqVO         分页条件
     * @param requestUserId 当前用户
     * @return 分页结果
     */
    PageResult<ReportJobDO> getJobPage(ReportJobPageReqVO reqVO, Long requestUserId);

    /**
     * 抢占任务：WAITING → RUNNING（CAS，retry_count + 1）
     *
     * @param jobId 任务编号
     * @return true = 抢占成功，调用方获得执行权；false = 已被别人抢走或状态不允许
     */
    boolean startJob(Long jobId);

    /**
     * 置成功：RUNNING → DONE
     *
     * @param jobId     任务编号
     * @param fileUrl   文件下载地址
     * @param totalRows 总行数
     * @return true = 迁移成功；false = 状态已不是 RUNNING（幂等：重复调用不会重复写文件）
     */
    boolean finishJob(Long jobId, String fileUrl, int totalRows);

    /**
     * 置失败：RUNNING → WAITING（可重试）或 FAILED（不可重试 / 次数耗尽）
     *
     * @param jobId      任务编号
     * @param reason     失败原因（内部会截断到 512 字符）
     * @param retryable  业务上是否可重试（数据源超时=可；参数非法=不可）
     * @return 迁移后的状态
     */
    int failJob(Long jobId, String reason, boolean retryable);

    /**
     * 推进断点：把某分片的进度写进 progress（**不参与状态机**）
     *
     * @param jobId        任务编号
     * @param progress     进度对象（会被序列化后落库）
     * @param totalRows    当前累计行数
     * @param shardIndex   本次分片号
     * @param shardTotal   分片总数
     */
    void saveProgress(Long jobId, ReportJobProgress progress, int totalRows, int shardIndex, int shardTotal);

    /**
     * 人工重试：FAILED → WAITING（**清空 progress**，因为数据可能已修好，分片需重新全跑）
     *
     * 为什么人工重试要清空进度：自动重试时"跳过已完成分片"是对的（同一任务、数据没变）；
     * 而人工重试通常发生在"数据已修好"之后，此时已完成分片里的数据是**旧口径**，
     * 跳过它们会让导出的文件新旧混杂。自动化不能做这个判断，人必须显式确认。
     *
     * **批量重试的安全边界（必须实现）**：一次只能重试同一个租户的任务。
     * 服务间调用（XXL-Job / 运维脚本）不带 `tenant-id` 头时，多租户插件不会追加租户条件，
     * 直接按 id 更新会**跨租户改别人的任务**。这里用"当前上下文的租户（无头则为全局租户 0）"
     * 与任务行的 tenant_id 比对，不一致即按"任务不存在"处理——既不报越权细节，也不越界。
     *
     * @param jobId 任务编号
     * @return 是否成功（CAS 未生效时也返回 true：并发重试的结果与本次相同）
     */
    boolean retryJob(Long jobId);

    /**
     * 僵尸任务回收（执行器崩溃兜底）：RUNNING 且心跳超时 → FAILED
     *
     * @return 回收条数
     */
    int recoverZombieJobs();

    /**
     * 扫描可执行的待执行任务（调度器用；按 id 升序 = FIFO）
     *
     * @param limit 最多返回条数
     * @return 任务列表
     */
    java.util.List<ReportJobDO> listWaitingJobs(int limit);

}
