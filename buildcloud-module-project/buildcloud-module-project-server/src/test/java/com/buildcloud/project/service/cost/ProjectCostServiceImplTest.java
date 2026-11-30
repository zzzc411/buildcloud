package com.buildcloud.project.service.cost;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import com.buildcloud.project.dal.dataobject.project.ProjectCostDO;
import com.buildcloud.project.dal.mysql.project.ProjectCostMapper;
import com.buildcloud.project.enums.ErrorCodeConstants;
import com.buildcloud.project.enums.cost.ProjectCostTypeConstants;
import com.buildcloud.project.enums.project.ProjectCostTypeEnum;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.iocoder.yudao.framework.test.core.util.AssertUtils.assertServiceException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ProjectCostServiceImpl} 的单元测试（H2，不依赖 Seata 与 project 之外的任何中间件）
 *
 * ========== 本类测什么、不测什么（边界写清楚，避免"看起来覆盖了分布式事务"） ==========
 * **测**：参与方自身的正确性——原子累加、首插并发、演示失败分支、参数校验、返回值 == 库值。
 * **不测**：跨服务全局回滚。那需要 TC + 两个服务 + 两条 undo_log，属集成测试范畴
 *         （见 material 侧的 {@code SeataOutboundServiceIntegrationTest}）。
 * 这样切分的理由：AT 的价值是"参与方不用写补偿代码"，所以参与方的单测**本来就不该**出现
 * 任何补偿逻辑；把回滚也塞进这里，会让人误以为参与方有补偿职责。
 *
 * @author buildcloud
 */
@Import(ProjectCostServiceImpl.class)
@Sql(scripts = "/sql/cost-test-tables.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
public class ProjectCostServiceImplTest extends BaseDbUnitTest {

    private static final Long PROJECT_ID = 9_800_001L;

    @Resource
    private ProjectCostServiceImpl projectCostService;

    @Resource
    private ProjectCostMapper projectCostMapper;

    // ========== 一、正常累加 ==========

    @Test
    public void testAccumulate_firstTime_insertsRow() {
        // 调用：首次归集 100 元材料成本
        BigDecimal amount = projectCostService.accumulateCost(buildReq(PROJECT_ID, "100.00", false));

        // 断言 1：返回值 == 库值（L3-10：不能只看返回值，也不能只看库）
        assertEquals(0, new BigDecimal("100.00").compareTo(amount));
        ProjectCostDO dbCost = projectCostMapper.selectByProjectIdAndCostType(
                PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType());
        assertNotNull(dbCost);
        assertEquals(0, new BigDecimal("100.00").compareTo(dbCost.getAmount()));
    }

    @Test
    public void testAccumulate_secondTime_accumulatesNotOverwrites() {
        // 连加三次：100 + 250.50 + 0.50 = 351.00
        // 若是"读-改-写"或"覆盖写"，最后只会剩 0.50 —— 这条用例就是钉住这一点
        projectCostService.accumulateCost(buildReq(PROJECT_ID, "100.00", false));
        projectCostService.accumulateCost(buildReq(PROJECT_ID, "250.50", false));
        BigDecimal finalAmount = projectCostService.accumulateCost(buildReq(PROJECT_ID, "0.50", false));

        assertEquals(0, new BigDecimal("351.00").compareTo(finalAmount));
        // 库值同样断言：SQL 自引用累加是否真的写进库
        assertEquals(0, new BigDecimal("351.00").compareTo(
                projectCostMapper.selectAmount(PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType())));
    }

    @Test
    public void testAccumulate_negativeAmount_reverses() {
        // 退料冲回：加 500 再减 120 → 380
        projectCostService.accumulateCost(buildReq(PROJECT_ID, "500.00", false));
        BigDecimal after = projectCostService.accumulateCost(buildReq(PROJECT_ID, "-120.00", false));

        assertEquals(0, new BigDecimal("380.00").compareTo(after));
    }

    @Test
    public void testAccumulate_differentCostType_independentRows() {
        // 同项目不同成本类型互不影响（唯一键是 project_id + cost_type）
        projectCostService.accumulateCost(buildReq(PROJECT_ID, "100.00", false));
        ProjectCostAccumulateReqDTO labor = buildReq(PROJECT_ID, "70.00", false);
        labor.setCostType(ProjectCostTypeEnum.LABOR.getCostType());
        projectCostService.accumulateCost(labor);

        assertEquals(0, new BigDecimal("100.00").compareTo(
                projectCostMapper.selectAmount(PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType())));
        assertEquals(0, new BigDecimal("70.00").compareTo(
                projectCostMapper.selectAmount(PROJECT_ID, ProjectCostTypeEnum.LABOR.getCostType())));
    }

    // ========== 二、并发：首插与累加都不丢钱 ==========

    @Test
    public void testAccumulate_concurrently_noLostUpdate() throws Exception {
        // 20 线程各加 10 元 → 必须恰好 200 元。
        // 这条用例的对手是两种缺陷：
        // ① 读-改-写丢更新（最后远小于 200）；
        // ② 并发首插撞 uk_project_cost 抛 DuplicateKeyException（用例直接红）。
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failed = new AtomicInteger();
        // 收集异常本身而不只是计数：并发用例失败时，"哪个异常"决定排查方向
        // （唯一键冲突 → 首插竞态；锁超时 → H2 LOCK_TIMEOUT；NPE → 逻辑缺陷）。
        java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        projectCostService.accumulateCost(buildReq(PROJECT_ID, "10.00", false));
                    } catch (Throwable e) {
                        failed.incrementAndGet();
                        errors.add(e);
                    }
                });
            }
            ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            pool.shutdown();
            // 必须等所有任务结束再断言：shutdown() 只是"不再收新任务"，不阻塞等待。
            // 少了这一句，断言会在线程还没写完时执行 —— 读到 null/较小值，用例变成随机红
            // （本用例第一版就踩了这个坑：报表为空 → BigDecimal.compareTo(null) 抛 NPE）。
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "并发任务未在 30 秒内结束");
            // 断言 1：没有线程抛异常（否则下面的金额断言会掩盖"少了几个线程的贡献"）
            assertEquals(0, failed.get(), "并发累加出现异常：" + errors);
        } finally {
            pool.shutdownNow();
        }
        // 断言 2：库里的最终值 = 20 × 10
        assertEquals(0, new BigDecimal("200.00").compareTo(
                projectCostMapper.selectAmount(PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType())));
    }

    // ========== 三、演示失败分支（Seata 回滚的触发点） ==========

    @Test
    public void testAccumulate_throwWhen_throwsAndWritesNothing() {
        // 先正常加一笔，确认"失败不会破坏已有金额"
        projectCostService.accumulateCost(buildReq(PROJECT_ID, "100.00", false));

        // 演示失败：throwWhen=true
        assertServiceException(() -> projectCostService.accumulateCost(
                        buildReq(PROJECT_ID, "50.00", true)),
                ErrorCodeConstants.PROJECT_COST_DEMO_THROW, PROJECT_ID, new BigDecimal("50.00"));

        // 断言：库里的金额纹丝不动（100 而不是 150）——这是"参与方没有产生任何写入"的证明，
        // 也就是发起方（material）能被回滚的前提：失败点在写库之前
        assertEquals(0, new BigDecimal("100.00").compareTo(
                projectCostMapper.selectAmount(PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType())));
    }

    @Test
    public void testAccumulate_throwWhen_noRowCreated() {
        // 首笔就走失败分支：不能留下"金额 0 的归集行"
        assertServiceException(() -> projectCostService.accumulateCost(
                        buildReq(PROJECT_ID, "50.00", true)),
                ErrorCodeConstants.PROJECT_COST_DEMO_THROW, PROJECT_ID, new BigDecimal("50.00"));
        assertEquals(null, projectCostMapper.selectByProjectIdAndCostType(
                PROJECT_ID, ProjectCostTypeEnum.MATERIAL.getCostType()));
    }

    // ========== 四、参数校验与契约一致性 ==========

    @Test
    public void testAccumulate_zeroAmount_rejected() {
        assertServiceException(() -> projectCostService.accumulateCost(
                        buildReq(PROJECT_ID, "0.00", false)),
                ErrorCodeConstants.PROJECT_COST_AMOUNT_ZERO);
    }

    @Test
    public void testAccumulate_nullProject_rejected() {
        assertServiceException(() -> projectCostService.accumulateCost(
                        buildReq(null, "10.00", false)),
                ErrorCodeConstants.PROJECT_COST_PARAM_INVALID, null, ProjectCostTypeEnum.MATERIAL.getCostType());
    }

    @Test
    public void testAccumulate_invalidCostType_rejected() {
        ProjectCostAccumulateReqDTO reqDTO = buildReq(PROJECT_ID, "10.00", false);
        reqDTO.setCostType(99);
        assertServiceException(() -> projectCostService.accumulateCost(reqDTO),
                ErrorCodeConstants.PROJECT_COST_PARAM_INVALID, PROJECT_ID, 99);
    }

    @Test
    public void testAccumulate_nullRequest_rejected() {
        // Feign 传空 body 会走到这里：必须是业务错误码，不能 NPE
        assertServiceException(() -> projectCostService.accumulateCost(null),
                ErrorCodeConstants.PROJECT_COST_PARAM_INVALID, null, null);
    }

    @Test
    public void testCostTypeConstant_matchesEnum() {
        // api 模块的常量（调用方用）必须与 server 枚举（本服务用）一致。
        // 这条用例存在的理由：两处各写一份数字，靠"记得同步"的纪律在 lessons 里已失效过多次，
        // 所以把纪律变成断言。
        assertEquals(ProjectCostTypeConstants.MATERIAL, ProjectCostTypeEnum.MATERIAL.getCostType());
    }

    /**
     * 构造累加请求（材料成本 + 指定金额 + 指定失败开关）
     *
     * @param projectId 项目编号
     * @param amount    金额字符串（两位小数）
     * @param throwWhen 失败开关
     * @return 请求
     */
    private ProjectCostAccumulateReqDTO buildReq(Long projectId, String amount, boolean throwWhen) {
        ProjectCostAccumulateReqDTO reqDTO = new ProjectCostAccumulateReqDTO();
        reqDTO.setProjectId(projectId);
        reqDTO.setCostType(ProjectCostTypeEnum.MATERIAL.getCostType());
        reqDTO.setAmount(new BigDecimal(amount));
        reqDTO.setBizNo("OUT-1");
        reqDTO.setThrowWhen(throwWhen);
        return reqDTO;
    }

}
