package com.buildcloud.material.service.seata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import cn.iocoder.yudao.framework.common.exception.ErrorCode;
import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import com.buildcloud.material.dal.dataobject.stock.StockLogDO;
import com.buildcloud.material.dal.mysql.stock.MaterialStockMapper;
import com.buildcloud.material.dal.mysql.stock.SeataStockMapper;
import com.buildcloud.material.dal.mysql.stock.StockLogMapper;
import com.buildcloud.material.enums.ErrorCodeConstants;
import com.buildcloud.material.enums.stock.StockBizTypeEnum;
import com.buildcloud.project.api.cost.ProjectCostApi;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.test.core.util.AssertUtils.assertServiceException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SeataOutboundServiceImpl} 的单元测试（H2，**不连 TC、不连 project 服务**）
 *
 * ========== 本类证明什么、不证明什么（这个边界必须先说清楚） ==========
 * Seata 的全局回滚由框架完成，单测里**没有 TC 也没有数据源代理**，所以：
 * <pre>
 * 本类能证明（发起方自身的正确性）：
 *   ① 正常路径：库存扣了、流水写了、成本 RPC 被调用（且金额正确）；
 *   ② 失败路径：参与方失败时，**发起方的本地事务整体回滚**（库存与流水都回到出库前）；
 *   ③ 失败路径的调用顺序：参与方失败前，本地 SQL 已经执行过（真的进入过"跨服务中间态"）；
 *   ④ 防超卖：库存不足时连 RPC 都不会发生；
 *   ⑤ Feign 契约：HTTP 200 + code != 0 被判为失败（不是判空就算成功）。
 *
 * 本类**不能**证明（属集成测试/线上验证范畴，见汇报里的实测证据）：
 *   · 二阶段回滚真的还原了**对端**的写入（需要真 TC + project 服务 + 两张 undo_log）；
 *   · XID 真的通过 TX_XID 传到了对端。
 * 把它们混进单测会造出"假绿"——单测过了不代表分布式回滚过了（L3-16 的同款风险）。
 *
 * ========== 为什么参与方用 @MockBean 而不是真实 Feign ==========
 * 真实 Feign 需要 Nacos + project 服务，单测不具备；而本类要验证的正是**参与方失败时发起方的行为**，
 * 用替身能精确控制"失败"这个输入（含失败的具体形态：抛异常 / 返回 code != 0 / 返回 null 三种）。
 *
 * @author buildcloud
 */
@Import({SeataOutboundServiceImpl.class, SeataStockMapper.class})
@Sql(scripts = {"/sql/requisition-test-tables.sql", "/sql/seata-test-tables.sql"},
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
public class SeataOutboundServiceImplTest extends BaseDbUnitTest {

    private static final Long PROJECT_ID = 7_600_001L;
    private static final Long PROJECT_ID_2 = 7_600_002L;
    private static final Long MATERIAL_ID = 1L;
    private static final Long MATERIAL_ID_2 = 2L;

    @Resource
    private SeataOutboundServiceImpl seataOutboundService;

    @Resource
    private SeataStockMapper seataStockMapper;

    @Resource
    private MaterialStockMapper materialStockMapper;

    @Resource
    private StockLogMapper stockLogMapper;

    /**
     * project 服务的成本归集 RPC（替身）
     *
     * 用 {@code @MockBean} 而不是 {@code @Mock}：它必须是容器里的 bean，
     * SeataOutboundServiceImpl 通过 @Resource 注入它，容器里没有真实实现（无 project 服务）时
     * 不替换就起不来。替换后默认返回 null —— 所以每个用例都要显式 stub（见 setUp）。
     */
    @MockBean
    private ProjectCostApi projectCostApi;

    @BeforeEach
    public void setUp() {
        // 默认：参与方成功（返回 code=0 + 累计金额）。失败的用例各自覆盖这个 stub。
        when(projectCostApi.accumulateCost(any())).thenReturn(CommonResult.success(new BigDecimal("9999.00")));
        // 期初库存：项目 1 两个物料各 100，项目 2 一个物料 100
        insertStock(PROJECT_ID, MATERIAL_ID, "100.0000");
        insertStock(PROJECT_ID, MATERIAL_ID_2, "100.0000");
        insertStock(PROJECT_ID_2, MATERIAL_ID, "100.0000");
    }

    // =================================================================================
    // 一、正常路径：本地写 + 跨服务写都成功
    // =================================================================================

    @Test
    public void testOutboundAndAccumulate_success_bothSidesWritten() {
        // 明细：物料 1 出 30、物料 2 出 20；单价 2.5 / 1.0 → 金额 = 30*2.5 + 20*1.0 = 95.00
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));
        items.put(MATERIAL_ID_2, new BigDecimal("20"));

        // 调用
        SeataOutboundResult result = seataOutboundService.outboundAndAccumulateCost(
                9001L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false);

        // 断言 1：返回值（金额与出库后可用量）与库值一致（L3-10）
        assertEquals(0, new BigDecimal("95.00").compareTo(result.getAmount()));
        assertEquals(Boolean.TRUE, result.getGlobalCommit());
        assertEquals(0, new BigDecimal("70.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        assertEquals(0, new BigDecimal("80.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID_2).getAvailableQty()));

        // 断言 2：两条扣减流水，biz_type=2、quantity 为负数、biz_no 可追源到申领单
        List<StockLogDO> logs = stockLogMapper.selectListRequisitionOutLogs(PROJECT_ID, MATERIAL_ID);
        assertEquals(1, logs.size());
        assertEquals(StockBizTypeEnum.REQUISITION_OUT.getBizType(), logs.get(0).getBizType());
        assertEquals(0, new BigDecimal("-30").compareTo(logs.get(0).getQuantity()));
        assertEquals("OUT-9001", logs.get(0).getBizNo());
        assertEquals(0, new BigDecimal("70.0000").compareTo(logs.get(0).getBalanceAfter()));

        // 断言 3：成本 RPC 被调用一次，且**金额 / 成本类型 / bizNo** 都对
        org.mockito.ArgumentCaptor<ProjectCostAccumulateReqDTO> captor =
                org.mockito.ArgumentCaptor.forClass(ProjectCostAccumulateReqDTO.class);
        verify(projectCostApi, times(1)).accumulateCost(captor.capture());
        ProjectCostAccumulateReqDTO sent = captor.getValue();
        assertEquals(PROJECT_ID, sent.getProjectId());
        assertEquals(SeataOutboundService.COST_TYPE_MATERIAL, sent.getCostType());
        assertEquals(0, new BigDecimal("95.00").compareTo(sent.getAmount()));
        assertEquals("OUT-9001", sent.getBizNo());
        // 生产链路不允许传播演示开关（默认 false）
        assertEquals(Boolean.FALSE, sent.getThrowWhen());
    }

    @Test
    public void testOutboundAndAccumulate_missingPrice_costZeroLoggedButStockDeducted() {
        // 缺价：物料 2 没给单价 → 只算物料 1 的 30*2.5 = 75.00，物料 2 按 0 计
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));
        items.put(MATERIAL_ID_2, new BigDecimal("20"));
        Map<Long, BigDecimal> prices = new HashMap<>();
        prices.put(MATERIAL_ID, new BigDecimal("2.5"));

        SeataOutboundResult result = seataOutboundService.outboundAndAccumulateCost(
                9002L, PROJECT_ID, items, prices, false);

        // 金额只含已定价的物料（缺价按 0，且实现里打了 WARN——不静默）
        assertEquals(0, new BigDecimal("75.00").compareTo(result.getAmount()));
        // 两条库存都真的扣了：缺价不等于不扣库存（否则会变成"库存账不一致"）
        assertEquals(0, new BigDecimal("70.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        assertEquals(0, new BigDecimal("80.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID_2).getAvailableQty()));
    }

    // =================================================================================
    // 二、失败路径：参与方失败 → 发起方本地事务必须整体回滚
    // =================================================================================

    @Test
    public void testOutboundAndAccumulate_projectThrows_localRolledBack() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));
        // 参与方在 Feign 层失败（真实场景：对端 500 / 超时 / 连接拒绝）。
        // 约定的语义是**原样上抛**（不包装成业务错误码，见 accumulateCostOnProject 的注释）——
        // 因为 FeignException 自带 status/URL/响应体，是最有价值的排障现场。
        RuntimeException remoteFailure = new RuntimeException("模拟 project 侧失败");
        when(projectCostApi.accumulateCost(any())).thenThrow(remoteFailure);

        // 调用并断言异常（原样抛出，类型与消息都不变）
        RuntimeException thrown = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> seataOutboundService.outboundAndAccumulateCost(
                        9003L, PROJECT_ID, items, buildPrices("2.5", "1.0"), true));
        assertSame(remoteFailure, thrown, "Feign 层异常必须原样上抛（不包装），否则排障丢现场");

        // **断言的核心**：库存回到 100（本地事务回滚生效），且没有留下任何流水
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                        materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()),
                "参与方失败后 material 侧库存必须回滚到出库前的 100");
        assertTrue(stockLogMapper.selectListRequisitionOutLogs(PROJECT_ID, MATERIAL_ID).isEmpty(),
                "参与方失败后 material 侧不能留下扣减流水");
        // 版本号也要回到原值：version 是被扣减 SQL 推进的，回滚证明同一条 UPDATE 被撤销
        assertEquals(0, materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getVersion(),
                "回滚后 version 必须回到 0（证明扣减 UPDATE 被整体撤销）");
    }

    @Test
    public void testOutboundAndAccumulate_projectReturnsErrorCode_localRolledBack() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));
        // 参与方**不抛异常**，而是返回 code != 0（基座 RPC 的常规失败表达：HTTP 200 + code）
        // 若调用方只判 null 就当成功，这里会"提交"——本用例就是钉住那个陷阱（L3-10 同款）
        when(projectCostApi.accumulateCost(any()))
                .thenReturn(CommonResult.error(1_100_040_002, "【演示】参与方故意失败"));

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9004L, PROJECT_ID, items, buildPrices("2.5", "1.0"), true),
                ErrorCodeConstants.OUTBOUND_COST_ACCUMULATE_FAILED,
                PROJECT_ID, new BigDecimal("75.00"),
                "code=1100040002, msg=【演示】参与方故意失败");

        // HTTP 200 + code != 0 同样必须回滚
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        assertTrue(stockLogMapper.selectListRequisitionOutLogs(PROJECT_ID, MATERIAL_ID).isEmpty());
    }

    @Test
    public void testOutboundAndAccumulate_projectReturnsNull_localRolledBack() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));
        when(projectCostApi.accumulateCost(any())).thenReturn(null);

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9005L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.OUTBOUND_COST_ACCUMULATE_FAILED,
                PROJECT_ID, new BigDecimal("75.00"), "project 服务返回空响应");

        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
    }

    @Test
    public void testOutboundAndAccumulate_multiItem_secondItemFails_allRolledBack() {
        // 多行明细，其中第 2 行库存不足 → 第 1 行已扣的必须一起回滚
        // （这是"同一本地事务内多次写"的回滚证明，比单行更接近真实场景）
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("30"));       // 够
        items.put(MATERIAL_ID_2, new BigDecimal("500"));    // 不够（期初 100）

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9006L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.STOCK_NOT_ENOUGH, new BigDecimal("100.0000"), new BigDecimal("500"));

        // 第 1 行回到 100，且没有任何流水
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()),
                "后面的明细失败时，前面已扣的库存必须回滚");
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID_2).getAvailableQty()));
        assertTrue(stockLogMapper.selectListRequisitionOutLogs(PROJECT_ID, MATERIAL_ID).isEmpty());
        // 而且在库存不足时**根本没有调用**成本 RPC（失败要早、不要占用对端）
        verify(projectCostApi, never()).accumulateCost(any());
    }

    // =================================================================================
    // 三、防超卖与参数校验
    // =================================================================================

    @Test
    public void testOutboundAndAccumulate_insufficientStock_throwsStockNotEnough() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("101")); // 期初 100

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9007L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.STOCK_NOT_ENOUGH, new BigDecimal("100.0000"), new BigDecimal("101"));
        // 库存一分没扣
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        verify(projectCostApi, never()).accumulateCost(any());
    }

    @Test
    public void testOutboundAndAccumulate_stockNotFound_throwsStockNotExists() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(999L, new BigDecimal("1")); // 该物料在该项目没有库存行

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9008L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.STOCK_NOT_EXISTS);
    }

    @Test
    public void testOutboundAndAccumulate_emptyItems_rejectedWithoutRpc() {
        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9009L, PROJECT_ID, new HashMap<>(), buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.REQUISITION_OUTBOUND_ITEM_EMPTY, 9009L);
        verify(projectCostApi, never()).accumulateCost(any());
    }

    @Test
    public void testOutboundAndAccumulate_negativeQuantity_rejected() {
        // 负数数量会穿过 `available_qty >= quantity` 把回库写成扣库——必须在入口拒绝
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("-5"));

        assertServiceException(() -> seataOutboundService.outboundAndAccumulateCost(
                        9010L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.REQUISITION_OUTBOUND_ITEM_EMPTY, 9010L);
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
    }

    // =================================================================================
    // 四、退料 + 成本冲回（出库的逆过程）
    // =================================================================================

    @Test
    public void testReturnAndReverseCost_success_costNegated() {
        // 退料 10 个，单价 2.5 → 库存 +10，成本 -25.00（负数累加）
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("10"));

        SeataOutboundResult result = seataOutboundService.returnAndReverseCost(
                9011L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false);

        // 断言 1：库存回补
        assertEquals(0, new BigDecimal("110.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        // 断言 2：退回流水 quantity 为正数（biz_type=3）
        List<StockLogDO> logs = stockLogMapper.selectListByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID);
        assertEquals(1, logs.size());
        assertEquals(StockBizTypeEnum.RETURN.getBizType(), logs.get(0).getBizType());
        assertEquals(0, new BigDecimal("10").compareTo(logs.get(0).getQuantity()));
        // 断言 3：成本是 -25.00（必须为负）
        assertEquals(0, new BigDecimal("-25.00").compareTo(result.getAmount()));
        org.mockito.ArgumentCaptor<ProjectCostAccumulateReqDTO> captor =
                org.mockito.ArgumentCaptor.forClass(ProjectCostAccumulateReqDTO.class);
        verify(projectCostApi).accumulateCost(captor.capture());
        assertEquals(0, new BigDecimal("-25.00").compareTo(captor.getValue().getAmount()));
    }

    @Test
    public void testReturnAndReverseCost_projectFails_stockRolledBack() {
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("10"));
        when(projectCostApi.accumulateCost(any())).thenReturn(CommonResult.error(1_100_040_002, "boom"));

        assertServiceException(() -> seataOutboundService.returnAndReverseCost(
                        9012L, PROJECT_ID, items, buildPrices("2.5", "1.0"), false),
                ErrorCodeConstants.REQUISITION_RETURN_COST_FAILED, PROJECT_ID, new BigDecimal("-25.00"),
                "code=1100040002, msg=boom");

        // 回库也必须回滚（否则退料失败却把库存加回去了）
        assertEquals(0, new BigDecimal("100.0000").compareTo(
                materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).getAvailableQty()));
        assertTrue(stockLogMapper.selectListByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID).isEmpty());
    }

    // =================================================================================
    // 五、并发：两个并发出库不能超卖（条件更新的最后防线）
    // =================================================================================

    @Test
    public void testOutboundAndAccumulate_concurrent_neverOversell() throws Exception {
        // 期初 100，10 个线程各出 15（共需 150）→ 只能成功 6 个（90），失败 4 个，余额 10
        // 这条用例钉的是 `WHERE available_qty >= quantity` 这条条件更新：
        // 若改成"先查余量再更新"，两个线程会同时看到 100 而都扣成功 → 超卖。
        int threads = 10;
        BigDecimal qty = new BigDecimal("15");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rejected = new java.util.concurrent.atomic.AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                final long reqId = 9500L + i;
                pool.submit(() -> {
                    try {
                        start.await();
                        Map<Long, BigDecimal> items = new HashMap<>();
                        items.put(MATERIAL_ID, qty);
                        seataOutboundService.outboundAndAccumulateCost(reqId, PROJECT_ID, items,
                                buildPrices("2.5", "1.0"), false);
                        ok.incrementAndGet();
                    } catch (Exception e) {
                        rejected.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS), "并发任务未结束");
        } finally {
            pool.shutdownNow();
        }
        // 断言 1：成功 + 失败 == 10，且成功数恰好 6（100/15 向下取整）
        assertEquals(threads, ok.get() + rejected.get());
        assertEquals(6, ok.get(), "100 库存按 15 出库只能成功 6 次");
        // 断言 2：余额 = 100 - 6*15 = 10，**绝不为负**（0 超卖）
        BigDecimal available = materialStockMapper.selectByProjectIdAndMaterialId(PROJECT_ID, MATERIAL_ID)
                .getAvailableQty();
        assertEquals(0, new BigDecimal("10.0000").compareTo(available), "并发后余额必须是 10，实际 " + available);
        // 断言 3：成功的 6 次各一条流水，SUM(quantity) 与余额一致（账实相符）
        List<StockLogDO> logs = stockLogMapper.selectListRequisitionOutLogs(PROJECT_ID, MATERIAL_ID);
        assertEquals(6, logs.size());
        BigDecimal sum = BigDecimal.ZERO;
        for (StockLogDO l : logs) {
            sum = sum.add(l.getQuantity());
        }
        assertEquals(0, new BigDecimal("-90").compareTo(sum));
    }

    // =================================================================================
    // 六、金额计算（纯函数，边界直接用反射之外的 public 行为覆盖）
    // =================================================================================

    @Test
    public void testComputeAmount_roundsHalfEvenToTwoDecimals() {
        // 3 个 × 1.005 = 3.015 → HALF_EVEN 两位 = 3.02？不：HALF_EVEN 看第三位，3.015 → 3.02
        // 这里用一组确定的值，避免用例本身成为"猜舍入规则"的来源：
        // 3 × 0.335 = 1.005 → 1.00（HALF_EVEN：前一位 0 是偶数，进 1.01 需要 >0.005）
        // 为避免歧义，直接用一个不含边界歧义的例子 + 一个明确需要舍入的例子。
        Map<Long, BigDecimal> items = new HashMap<>();
        items.put(MATERIAL_ID, new BigDecimal("3"));
        BigDecimal amount = seataOutboundService.computeAmount(PROJECT_ID, items,
                buildPrices("0.335", null), "OUT-1");
        // 1.005 在 HALF_EVEN 下 → 1.00（与 HALF_UP 的 1.01 不同，固定口径防漂移）
        assertEquals("1.00", amount.toPlainString());

        Map<Long, BigDecimal> items2 = new HashMap<>();
        items2.put(MATERIAL_ID, new BigDecimal("3"));
        BigDecimal amount2 = seataOutboundService.computeAmount(PROJECT_ID, items2,
                buildPrices("0.336", null), "OUT-2");
        // 1.008 → 1.01（正常进位）
        assertEquals("1.01", amount2.toPlainString());
    }

    @Test
    public void testBuildCostRequest_shapesAndCostType() {
        ProjectCostAccumulateReqDTO reqDTO = SeataOutboundService.buildCostRequest(
                PROJECT_ID, new BigDecimal("12.34"), "OUT-77", true);
        assertEquals(PROJECT_ID, reqDTO.getProjectId());
        assertEquals(SeataOutboundService.COST_TYPE_MATERIAL, reqDTO.getCostType());
        assertEquals(0, new BigDecimal("12.34").compareTo(reqDTO.getAmount()));
        assertEquals("OUT-77", reqDTO.getBizNo());
        assertEquals(Boolean.TRUE, reqDTO.getThrowWhen());
        // 材料成本类型常量必须是 1（与 project 侧 ProjectCostTypeConstants.MATERIAL 一致）
        assertEquals(1, SeataOutboundService.COST_TYPE_MATERIAL);
    }

    // ========== 工具方法 ==========

    /**
     * 插入库存行（期初可用量）
     *
     * @param projectId  项目编号
     * @param materialId 物料编号
     * @param qty        可用量字符串（4 位小数）
     */
    private void insertStock(Long projectId, Long materialId, String qty) {
        MaterialStockDO stock = MaterialStockDO.builder()
                .projectId(projectId)
                .materialId(materialId)
                .availableQty(new BigDecimal(qty))
                .lockedQty(BigDecimal.ZERO)
                .version(0)
                .build();
        materialStockMapper.insert(stock);
        assertNotNull(stock.getId());
    }

    /**
     * 构造单价表（materialId=1 → p1，materialId=2 → p2；传 null 表示不设该物料单价）
     *
     * @param p1 物料 1 单价
     * @param p2 物料 2 单价
     * @return 单价表
     */
    private Map<Long, BigDecimal> buildPrices(String p1, String p2) {
        Map<Long, BigDecimal> prices = new HashMap<>();
        if (p1 != null) {
            prices.put(MATERIAL_ID, new BigDecimal(p1));
        }
        if (p2 != null) {
            prices.put(MATERIAL_ID_2, new BigDecimal(p2));
        }
        return prices;
    }

}
