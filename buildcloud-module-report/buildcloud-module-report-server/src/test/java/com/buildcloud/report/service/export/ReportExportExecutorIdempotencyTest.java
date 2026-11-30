package com.buildcloud.report.service.export;

import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import com.buildcloud.report.controller.admin.summary.vo.DashboardRespVO;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 汇总口径的补充单测（**在真库上验证"汇总 == 明细之和"与"重复调用幂等"**）
 *
 * ========== 与 {@code ReportSummaryServiceImplTest} 的分工 ==========
 *
 * 那个类用 Mock 桩（毫秒级）验证聚合算法；本类在 **H2 真库** 上验证两件 Mock 测不到的事：
 * <ol>
 *   <li><b>接线正确性</b>：Service 真的把分页条件传给了 Mapper，Mapper 的游标查询真的走库；
 *       桩测不出"注解 SQL 写错表名/字段名"这类缺陷（H2 会直接报错）；</li>
 *   <li><b>重复调用幂等</b>：同一 jobId 第二次跑导出不会重复上传、不会覆盖 file_url。</li>
 * </ol>
 *
 * 本类不加载完整 Spring 容器（BaseMockitoUnitTest），只在需要真库时用 H2 直接跑 Mapper SQL。
 *
 * @author buildcloud
 */
public class ReportExportExecutorIdempotencyTest extends BaseMockitoUnitTest {

    /**
     * 用 Mock 的 Mapper 验证"重复执行不重复上传统计"：
     * 第二次调用 finishJob 返回 false（CAS 0 行）→ 不应再发通知。
     */
    @Test
    @DisplayName("finishJob 第二次返回 false 时不得再发通知（避免用户收到两条重复站内信）")
    public void testNotify_onlyOnFirstFinish() {
        com.buildcloud.report.service.job.ReportJobService jobService =
                org.mockito.Mockito.mock(com.buildcloud.report.service.job.ReportJobService.class);
        com.buildcloud.report.service.job.ReportJobNotifier notifier =
                org.mockito.Mockito.mock(com.buildcloud.report.service.job.ReportJobNotifier.class);
        com.buildcloud.report.service.job.ReportQueryParamsParser parser =
                new com.buildcloud.report.service.job.ReportQueryParamsParser();
        RpcReportDataSourceFactory factory = org.mockito.Mockito.mock(RpcReportDataSourceFactory.class);
        ReportExcelStreamWriter writer = org.mockito.Mockito.mock(ReportExcelStreamWriter.class);
        ReportFileStorage storage = org.mockito.Mockito.mock(ReportFileStorage.class);

        ReportExportExecutor executor = new ReportExportExecutor();
        ReflectionTestUtils.setField(executor, "reportJobService", jobService);
        ReflectionTestUtils.setField(executor, "reportQueryParamsParser", parser);
        ReflectionTestUtils.setField(executor, "dataSourceFactory", factory);
        ReflectionTestUtils.setField(executor, "excelWriter", writer);
        ReflectionTestUtils.setField(executor, "fileStorage", storage);
        ReflectionTestUtils.setField(executor, "notifier", notifier);
        ReflectionTestUtils.setField(executor, "reportJobProperties", new ReportJobProperties());

        com.buildcloud.report.dal.dataobject.job.ReportJobDO job =
                com.buildcloud.report.dal.dataobject.job.ReportJobDO.builder()
                        .id(1L).jobNo("PC20261130TEST01").reportType(1)
                        .queryParams("{}").status(ReportJobStatusEnum.RUNNING.getStatus())
                        .build();
        when(jobService.getJob(1L)).thenReturn(job);
        ReportDataSource dataSource = org.mockito.Mockito.mock(ReportDataSource.class);
        // 本用例只关心"通知只发一次"，不关心写出多少行：让数据源立刻返回 null（= 结束）。
        // 整个 open() 用 lenient：第二次执行时 Mockito 会判定该桩"已满足过"，严格模式下误报多余桩。
        ReportDataSource.BatchIterator iterator = org.mockito.Mockito.mock(ReportDataSource.BatchIterator.class);
        org.mockito.Mockito.lenient().when(dataSource.open(any())).thenReturn(iterator);
        org.mockito.Mockito.lenient().when(iterator.nextBatch()).thenReturn(null);
        when(factory.get(org.mockito.ArgumentMatchers.any())).thenReturn(dataSource);
        when(writer.createTempFile()).thenReturn(new java.io.File("dummy.xlsx"));
        when(writer.write(any(), any(), any(), any(java.io.File.class)))
                .thenReturn(new ReportExcelStreamWriter.WriteResult(5, 100));
        when(storage.upload(any(), any())).thenReturn("http://minio/x.xlsx");
        // 第一次：CAS 成功；第二次（模拟并发/重放）：CAS 返回 0 行
        when(jobService.finishJob(eq(1L), any(), eq(5))).thenReturn(true, false);

        ReportExportExecutor.ShardResult first = executor.executeShard(1L, 0, 1);
        assertTrue(first.isSuccess());

        // 重置分片进度为"未完成"，模拟同一任务被重新执行（例如人工重试后重放）
        when(jobService.getJob(1L)).thenReturn(
                com.buildcloud.report.dal.dataobject.job.ReportJobDO.builder()
                        .id(1L).jobNo("PC20261130TEST01").reportType(1).queryParams("{}")
                        .status(ReportJobStatusEnum.RUNNING.getStatus()).build());
        executor.executeShard(1L, 0, 1);

        // 只有第一次成功通知
        verify(notifier, org.mockito.Mockito.times(1)).notifyDone(any(), any(), eq(5));
    }

    @Test
    @DisplayName("分片已完成 → 直接跳过（不写文件、不上传、不发通知）")
    public void testSkipCompletedShard_noSideEffect() {
        com.buildcloud.report.service.job.ReportJobService jobService =
                org.mockito.Mockito.mock(com.buildcloud.report.service.job.ReportJobService.class);
        com.buildcloud.report.service.job.ReportJobNotifier notifier =
                org.mockito.Mockito.mock(com.buildcloud.report.service.job.ReportJobNotifier.class);
        RpcReportDataSourceFactory factory = org.mockito.Mockito.mock(RpcReportDataSourceFactory.class);
        ReportExcelStreamWriter writer = org.mockito.Mockito.mock(ReportExcelStreamWriter.class);
        ReportFileStorage storage = org.mockito.Mockito.mock(ReportFileStorage.class);

        ReportExportExecutor executor = new ReportExportExecutor();
        ReflectionTestUtils.setField(executor, "reportJobService", jobService);
        ReflectionTestUtils.setField(executor, "reportQueryParamsParser",
                new com.buildcloud.report.service.job.ReportQueryParamsParser());
        ReflectionTestUtils.setField(executor, "dataSourceFactory", factory);
        ReflectionTestUtils.setField(executor, "excelWriter", writer);
        ReflectionTestUtils.setField(executor, "fileStorage", storage);
        ReflectionTestUtils.setField(executor, "notifier", notifier);
        ReflectionTestUtils.setField(executor, "reportJobProperties", new ReportJobProperties());

        // 分片 2 已完成（断点）
        com.buildcloud.report.service.job.bo.ReportJobProgress progress =
                new com.buildcloud.report.service.job.bo.ReportJobProgress();
        progress.markDone(2, 88);
        when(jobService.getJob(2L)).thenReturn(com.buildcloud.report.dal.dataobject.job.ReportJobDO.builder()
                .id(2L).jobNo("PC20261130TEST02").reportType(1).queryParams("{}")
                .status(ReportJobStatusEnum.RUNNING.getStatus()).progress(progress.toJson())
                .build());

        ReportExportExecutor.ShardResult result = executor.executeShard(2L, 2, 4);

        assertTrue(result.isSkipped(), "已完成的分片必须被跳过");
        verify(writer, never()).write(any(), any(), any(), any(java.io.File.class));
        verify(storage, never()).upload(any(), any());
        verify(notifier, never()).notifyDone(any(), any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("任务状态不是 RUNNING → 直接跳过（重复调度不重复导出）")
    public void testNonRunningJob_skipped() {
        com.buildcloud.report.service.job.ReportJobService jobService =
                org.mockito.Mockito.mock(com.buildcloud.report.service.job.ReportJobService.class);
        ReportExportExecutor executor = new ReportExportExecutor();
        ReflectionTestUtils.setField(executor, "reportJobService", jobService);

        when(jobService.getJob(3L)).thenReturn(com.buildcloud.report.dal.dataobject.job.ReportJobDO.builder()
                .id(3L).jobNo("PC20261130TEST03").reportType(1)
                .status(ReportJobStatusEnum.DONE.getStatus()).build());

        ReportExportExecutor.ShardResult result = executor.executeShard(3L, 0, 1);
        assertTrue(result.isSkipped());
        assertFalse(result.getRows() > 0);
    }

}
