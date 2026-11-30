package com.buildcloud.report.service.job;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.buildcloud.report.controller.admin.job.vo.ReportJobCreateReqVO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.dal.mysql.job.ReportJobMapper;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import com.buildcloud.report.service.job.bo.ReportJobProgress;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ReportJobServiceImpl} 状态机单测（H2，不依赖 MySQL 之外的任何中间件）
 *
 * ========== 覆盖的验收点（任务书 ⑤） ==========
 *
 * 1. **WAITING → RUNNING → DONE** 主链路；
 * 2. **FAILED 重试**：可重试错误回 WAITING；不可重试错误直接 FAILED；
 * 3. **超阈值 FAILED**：抢占次数达到 max-retry-count 后不再回 WAITING；
 * 4. **幂等**：重复 startJob 失败（只有一个执行器能抢到）；重复 finishJob 不覆盖文件地址；
 * 5. **L3-10 口径**：每条断言同时看「Service 返回值」与「库里的值」，
 *    避免"库里对、返回值错"这类缺陷被漏掉（W3 实证过的坑）。
 *
 * ========== 为什么这一层用 H2 而不是 Mock Mapper ==========
 *
 * 本类的全部价值在于 **CAS SQL 的影响行数语义**（{@code WHERE status = 0} 到底能不能挡住第二次抢占）。
 * Mock Mapper 只能验证"我调用了一个叫 casToRunning 的方法"，验证不了 SQL 本身——
 * 而 R-5 的教训（W5 CAS 类缺陷）恰恰都出在 SQL 上。所以用真库（H2）+ 真 SQL。
 *
 * @author buildcloud
 */
@Import({ReportJobServiceImpl.class, ReportQueryParamsParser.class, ReportJobProperties.class})
@Sql(scripts = "/sql/report-test-tables.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
public class ReportJobServiceImplTest extends BaseDbUnitTest {

    private static final long USER_ID = 1L;

    @Resource
    private ReportJobServiceImpl reportJobService;

    @Resource
    private ReportJobMapper reportJobMapper;

    // ========== 一、建任务 ==========

    @Test
    public void testCreateJob_initialState_waiting() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{\"projectId\":1}");

        // 返回值 == 库值（L3-10：两边都断）
        assertNotNull(jobId);
        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertNotNull(dbJob);
        assertEquals(ReportJobStatusEnum.WAITING.getStatus(), dbJob.getStatus());
        assertEquals(ReportTypeEnum.PROJECT_COST.getReportType(), dbJob.getReportType());
        assertEquals(USER_ID, dbJob.getRequestUserId());
        assertEquals(0, dbJob.getRetryCount());
        // 任务号格式：2 位类型码 + 14 位时间 + 6 位随机 = 22 位
        assertEquals(22, dbJob.getJobNo().length());
        assertTrue(dbJob.getJobNo().startsWith("PC"), "任务号应以类型码 PC 开头，实际=" + dbJob.getJobNo());
    }

    @Test
    public void testCreateJob_sameParamsWithinWindow_reuseSameJob() {
        // 60 秒内同人同类型同参数提交两次 → 复用同一个任务（防手抖重复提交）
        Long first = createJob(ReportTypeEnum.PAYMENT, "{\"projectId\":2,\"bizType\":1}");
        Long second = createJob(ReportTypeEnum.PAYMENT, "{\"projectId\":2,\"bizType\":1}");

        assertEquals(first, second, "同口径重复提交应复用同一任务");
    }

    @Test
    public void testCreateJob_differentParams_newJob() {
        Long first = createJob(ReportTypeEnum.PAYMENT, "{\"projectId\":2}");
        Long second = createJob(ReportTypeEnum.PAYMENT, "{\"projectId\":3}");
        assertTrue(!first.equals(second), "不同参数必须建不同任务");
    }

    @Test
    public void testCreateJob_invalidJson_throws() {
        ReportJobCreateReqVO reqVO = new ReportJobCreateReqVO();
        reqVO.setReportType(ReportTypeEnum.PROJECT_COST.getReportType());
        reqVO.setQueryParams("{not-json");
        assertThrows(Exception.class, () -> reportJobService.createJob(reqVO, USER_ID));
    }

    // ========== 二、主链路 WAITING → RUNNING → DONE ==========

    @Test
    public void testHappyPath_waitingToRunningToDone() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");

        // WAITING → RUNNING（抢占时 retry_count + 1）
        assertTrue(reportJobService.startJob(jobId));
        ReportJobDO running = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.RUNNING.getStatus(), running.getStatus());
        assertEquals(1, running.getRetryCount(), "抢占即记一次执行次数");

        // RUNNING → DONE
        assertTrue(reportJobService.finishJob(jobId, "http://minio.local/report/a.xlsx", 100));
        ReportJobDO done = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.DONE.getStatus(), done.getStatus());
        assertEquals("http://minio.local/report/a.xlsx", done.getFileUrl());
        assertEquals(100, done.getTotalRows());
        assertNull(done.getFailReason(), "成功后失败原因应被清空");
    }

    // ========== 三、幂等 ==========

    @Test
    public void testStartJob_twice_onlyFirstWins() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        assertTrue(reportJobService.startJob(jobId));
        // 第二个执行器抢同一个任务必须失败（CAS 的 WHERE status = 0 挡住）
        assertFalse(reportJobService.startJob(jobId), "重复抢占必须返回 false");

        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(1, dbJob.getRetryCount(), "被拒绝的抢占不应增加执行次数");
    }

    @Test
    public void testStartJob_afterDone_rejected() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);
        reportJobService.finishJob(jobId, "http://u/1.xlsx", 10);

        // 已完成的任务不能再被抢占（否则会重复生成文件）
        assertFalse(reportJobService.startJob(jobId));
        assertEquals(ReportJobStatusEnum.DONE.getStatus(), reportJobMapper.selectById(jobId).getStatus());
    }

    @Test
    public void testFinishJob_twice_keepsFirstFileUrl() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);

        assertTrue(reportJobService.finishJob(jobId, "http://u/first.xlsx", 10));
        // 第二次（重复回调）必须无效，且**不能覆盖**已回填的地址
        assertFalse(reportJobService.finishJob(jobId, "http://u/second.xlsx", 20));

        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals("http://u/first.xlsx", dbJob.getFileUrl(), "重复置成功不应覆盖文件地址");
        assertEquals(10, dbJob.getTotalRows());
    }

    // ========== 四、失败与重试 ==========

    @Test
    public void testFailJob_retryable_backToWaiting() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);

        // 第 1 次失败（可重试）→ 回 WAITING，retry_count 已经是 1
        int status = reportJobService.failJob(jobId, "数据源超时", true);
        assertEquals(ReportJobStatusEnum.WAITING.getStatus(), status);
        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.WAITING.getStatus(), dbJob.getStatus());
        assertEquals(1, dbJob.getRetryCount());
        assertEquals("数据源超时", dbJob.getFailReason(), "失败原因要留在库上便于排障");
    }

    @Test
    public void testFailJob_notRetryable_directFailed() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);

        // 不可重试（参数非法这类）→ 直接终态，不做无意义的重试
        int status = reportJobService.failJob(jobId, "查询参数不合法", false);
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(), status);
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(),
                reportJobMapper.selectById(jobId).getStatus());
    }

    @Test
    public void testFailJob_exhaustRetry_directFailed() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");

        // max-retry-count = 3（测试配置同生产默认）：第 1、2 次失败回 WAITING，第 3 次失败进 FAILED
        for (int attempt = 1; attempt <= 2; attempt++) {
            assertTrue(reportJobService.startJob(jobId), "第 " + attempt + " 次抢占应成功");
            int status = reportJobService.failJob(jobId, "依赖抖动#" + attempt, true);
            assertEquals(ReportJobStatusEnum.WAITING.getStatus(), status,
                    "第 " + attempt + " 次失败（未到上限）应回 WAITING");
        }
        assertTrue(reportJobService.startJob(jobId), "第 3 次抢占应成功");
        int status = reportJobService.failJob(jobId, "依赖抖动#3", true);
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(), status,
                "第 3 次失败达到 max-retry-count，应进 FAILED 不再自动重试");

        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(), dbJob.getStatus());
        assertEquals(3, dbJob.getRetryCount());
        assertTrue(dbJob.getFailReason().contains("达到上限"), "终态失败原因应写明次数用尽，实际=" + dbJob.getFailReason());
    }

    @Test
    public void testFailJob_afterDone_ignored() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);
        reportJobService.finishJob(jobId, "http://u/ok.xlsx", 5);

        // 已成功的任务再报失败必须无效（否则用户的成果会被"失败"覆盖）
        int status = reportJobService.failJob(jobId, "迟到的失败回调", true);
        assertEquals(-1, status);
        assertEquals(ReportJobStatusEnum.DONE.getStatus(), reportJobMapper.selectById(jobId).getStatus());
    }

    // ========== 五、人工重试 ==========

    @Test
    public void testRetryJob_failedToWaiting_clearsProgress() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);
        // 造一份断点，验证人工重试会把它清空（理由见接口注释：数据已变，必须整份重导）
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(0, 50);
        reportJobService.saveProgress(jobId, progress, 50, 0, 4);
        reportJobService.failJob(jobId, "致命错误", false);

        assertTrue(reportJobService.retryJob(jobId));
        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.WAITING.getStatus(), dbJob.getStatus());
        assertEquals(0, dbJob.getRetryCount(), "人工重试应重置执行次数");
        assertEquals(0, dbJob.getTotalRows());
        assertNull(dbJob.getProgress(), "人工重试必须清空断点");
        assertNull(dbJob.getFailReason());
    }

    @Test
    public void testRetryJob_waitingJob_rejected() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        // 只有 FAILED 能人工重试
        assertThrows(Exception.class, () -> reportJobService.retryJob(jobId));
    }

    @Test
    public void testRetryJob_crossTenant_rejected() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);
        reportJobService.failJob(jobId, "致命错误", false);
        // 把任务改成别的租户（模拟"别人租户的任务"）
        reportJobMapper.update(null, Wrappers.<ReportJobDO>lambdaUpdate()
                .set(ReportJobDO::getTenantId, 99L)
                .eq(ReportJobDO::getId, jobId));

        // 当前上下文没有租户（= 全局租户 0），不允许重试别人租户的任务
        assertThrows(Exception.class, () -> reportJobService.retryJob(jobId),
                "跨租户重试必须被拒绝（无 tenant-id 头时多租户插件不追加条件，靠服务层拦）");
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(),
                reportJobMapper.selectById(jobId).getStatus());
    }

    // ========== 六、断点落库 ==========

    @Test
    public void testSaveProgress_persistedAndParsable() {
        Long jobId = createJob(ReportTypeEnum.MATERIAL_CONSUME, "{}");
        reportJobService.startJob(jobId);

        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(0, 100);
        progress.markRunning(1, java.util.Collections.singletonList(7L));
        reportJobService.saveProgress(jobId, progress, 100, 1, 2);

        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(1, dbJob.getShardIndex());
        assertEquals(2, dbJob.getShardTotal());
        assertEquals(100, dbJob.getTotalRows());
        ReportJobProgress restored = ReportJobProgress.parse(dbJob.getProgress());
        assertTrue(restored.isCompleted(0));
        assertFalse(restored.isCompleted(1));
        assertEquals(100, restored.totalDoneRows());
        assertEquals(1, restored.completedCount());
    }

    // ========== 七、僵尸回收 ==========

    @Test
    public void testRecoverZombieJobs_runningTooLong_becomesFailed() {
        Long jobId = createJob(ReportTypeEnum.PROJECT_COST, "{}");
        reportJobService.startJob(jobId);
        // 把心跳时间推到 1 小时前（zombie-minutes = 30），模拟"执行器被 kill 掉了，再没写过进度"
        reportJobMapper.update(null, Wrappers.<ReportJobDO>lambdaUpdate()
                .set(ReportJobDO::getUpdateTime, LocalDateTime.now().minusHours(1))
                .eq(ReportJobDO::getId, jobId));

        int recovered = reportJobService.recoverZombieJobs();
        assertEquals(1, recovered, "超时未心跳的 RUNNING 任务应被回收");
        ReportJobDO dbJob = reportJobMapper.selectById(jobId);
        assertEquals(ReportJobStatusEnum.FAILED.getStatus(), dbJob.getStatus());
        assertNotNull(dbJob.getFailReason());
    }

    // ========== 工具 ==========

    private Long createJob(ReportTypeEnum type, String queryParams) {
        ReportJobCreateReqVO reqVO = new ReportJobCreateReqVO();
        reqVO.setReportType(type.getReportType());
        reqVO.setQueryParams(queryParams);
        return reportJobService.createJob(reqVO, USER_ID);
    }

}
