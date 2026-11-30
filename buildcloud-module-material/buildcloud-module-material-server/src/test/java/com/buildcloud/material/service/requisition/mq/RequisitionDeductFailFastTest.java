package com.buildcloud.material.service.requisition.mq;

import com.buildcloud.material.dal.dataobject.requisition.RequisitionDO;
import com.buildcloud.material.dal.dataobject.requisition.RequisitionItemDO;
import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import com.buildcloud.material.dal.mysql.requisition.RequisitionItemMapper;
import com.buildcloud.material.dal.mysql.requisition.RequisitionMapper;
import com.buildcloud.material.dal.mysql.stock.MaterialStockMapper;
import com.buildcloud.material.dal.mysql.stock.StockLogMapper;
import com.buildcloud.material.enums.requisition.RequisitionStatusEnum;
import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.jdbc.Sql;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V2 落库链路的**快速失败（fail-fast）**契约回归用例
 *
 * ========== 这组用例是 W6-P5 压测缺陷（3390 单只扣了 1 单）的回归锁 ==========
 *
 * 压测实测（docs/testing/perf-report-first-round.md §4.2）：
 * <pre>
 *   已扣减(2) 单据数               : 3390
 *   真正写了扣减流水的             : 1
 *   bc_material_stock.available_qty: 1000000（期初值，12 分钟未变）
 *   pm:stock:8001:8001（Redis）    : 996610
 *   [deduct][V2 扣减完成] 日志条数 : 0
 * </pre>
 * 而同一窗口里 `StockLogMapper.insert` 成功 241 次、`deductCas` 影响 0 行 241 次。
 *
 * ========== 根因（本次实测确认，推翻了报告里"租户上下文为空"的假设） ==========
 *
 * 1. **不是租户上下文问题**：消费线程里 `TenantContextHolder` 确实有值，
 *    日志里的 SQL 是 `... AND tenant_id = 1`，参数 `1.0000, 8001, 8001, 1.0000` 全部正确。
 * 2. **真正的缺陷是「已扣减」分支的两处 commit 提前返回**（本类原来的 FIXME 位置）：
 *    <pre>
 *    [deduct][申领单不存在，丢弃消息]                 → return（无异常）
 *    [deduct][幂等：单据已处于状态 N，跳过扣减]        → return（无异常）
 *    </pre>
 *    这两条都是「**已经扣过，所以不再重复扣**」的语义，但同一笔事务里
 *    **什么生意都没做**——于是：流水没有、库存没减，而两者都没有任何异常。
 *    消费者看到方法正常返回 → ACK → 消息永久消失。
 *    V2 的提交接口是「客户端 30s 超时 + 重试」的形态（压测实测 P50 2.6s、P99 8.6s），
 *    超时重试必然让同一条消息被投递两次；**第 1 条还在消费者里跑，第 2 条就已经把单据推进到
 *    已扣减(2)**，等第 1 条到达幂等闸门时看到"已扣减"就直接 return——
 *    而它的扣减与流水也跟着消失了。这就是 3390 : 1 的比例来源。
 * 3. 另一个隐患：`requisitionId == null` 的消息**绕过整单闸门**，只依靠行级幂等；
 *    行级判据读的是 `bc_stock_log`，而分片表 `bc_stock_log_*` 与单表 `bc_stock_log` 的读路由
 *    一旦不一致，行级幂等就会失效。
 *
 * ========== 本类锁定什么 ==========
 *
 * | 编号 | 契约 |
 * | --- | --- |
 * | C1 | 「已扣减」但**本单本物料没有流水** = 账不平 → 必须抛异常（进重试/死信），不得静默 ACK |
 * | C2 | 「已扣减」且流水/库存都在 → 幂等跳过，不重复扣（正常的重复投递） |
 * | C3 | 单据不存在 → 抛异常（重投异常），不得静默丢掉一条扣减消息 |
 * | C4 | 消息缺 requisitionId → 抛异常，不得绕过整单闸门偷偷扣库 |
 *
 * @author buildcloud
 */
@Import({RequisitionDeductTransactionService.class, RequisitionDeductLocalTransactionService.class})
@Sql(scripts = "/sql/requisition-test-tables.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
public class RequisitionDeductFailFastTest extends BaseDbUnitTest {

    @Resource
    private RequisitionDeductTransactionService transactionService;

    @Resource
    private RequisitionMapper requisitionMapper;

    @Resource
    private RequisitionItemMapper requisitionItemMapper;

    @Resource
    private MaterialStockMapper materialStockMapper;

    @Resource
    private StockLogMapper stockLogMapper;

    // ================================================================================
    // C1：已扣减(2) 但 DB 里没有这笔扣减的流水与库存变化 → 账不平，必须抛异常
    //     （正是压测里 3389 张单据的形态）
    // ================================================================================

    @Test
    public void testDeduct_deductedStatusButNoLog_noSilentAck() {
        // 单据已被推到已扣减(2)，但库存还是期初 100（没扣）、流水 0 条 —— 复刻压测的现场
        insertStock(1L, 1L, "100");
        Long requisitionId = insertRequisition("REQ-GAP-1", 1L, RequisitionStatusEnum.DEDUCTED, 1L, "30");

        IllegalStateException ex = assertThrowsIllegalState(() ->
                        transactionService.deduct(message("REQ-GAP-1", requisitionId, 1L, item(1L, "30"))),
                "单据已是已扣减(2) 但本单没有任何扣减流水/库存变化 = 账不平，必须抛异常（否则消息被静默 ACK，"
                        + "账面永久少扣一块且无人知晓）");

        // 异常信息必须指出「账不平」而不是「幂等跳过」——这是运维/死信队列里唯一的线索
        assertTrueContains(ex.getMessage(), "账不平");
        // 而且必须把两个号码都带上，否则死信里无法回捞
        assertTrueContains(ex.getMessage(), "REQ-GAP-1");

        // 不得因为发现账不平就自己去补扣（补扣是对账 Job 的职责，不是消费者的）：
        // 库存仍是 100、流水仍是 0，状态仍是 2 —— 保持现场，交由人/对账 Job 决策
        assertQty("100", stockOf(1L, 1L).getAvailableQty());
        assertEquals(0, stockLogMapper.selectListByProjectIdAndMaterialId(1L, 1L).size());
        assertEquals(RequisitionStatusEnum.DEDUCTED.getStatus(),
                requisitionMapper.selectById(requisitionId).getStatus());
    }

    // ================================================================================
    // C2：正常的重复投递（单据已扣减且流水/库存都在）→ 幂等跳过
    // ================================================================================

    @Test
    public void testDeduct_deductedStatusAndLogExists_idempotentSkip() {
        insertStock(1L, 2L, "100");
        Long requisitionId = insertRequisition("REQ-IDEM-2", 1L, RequisitionStatusEnum.SUBMITTED, 2L, "30");
        RequisitionDeductMessage message = message("REQ-IDEM-2", requisitionId, 1L, item(2L, "30"));

        // 第一次：真扣（100 → 70，流水 1 条，状态 → 2）
        transactionService.deduct(message);
        assertQty("70", stockOf(1L, 2L).getAvailableQty());
        assertEquals(1, stockLogMapper.selectListByProjectIdAndMaterialId(1L, 2L).size());

        // 第二次：MQ 至少一次语义 / 客户端重试导致的重复投递 → 必须幂等跳过、**不抛异常**（ACK）
        transactionService.deduct(message);
        transactionService.deduct(message);

        assertQty("70", stockOf(1L, 2L).getAvailableQty(), "重复投递不得重复扣减");
        assertEquals(1, stockLogMapper.selectListByProjectIdAndMaterialId(1L, 2L).size(),
                "重复投递不得再写流水");
        assertEquals(RequisitionStatusEnum.DEDUCTED.getStatus(),
                requisitionMapper.selectById(requisitionId).getStatus());
    }

    /**
     * C2b：**有流水但数量对不上** → 也是账不平，必须抛异常
     *
     * <p>这是评审（code-reviewer 七维度之"正确性"）发现的缺口：
     * 第一版修复只断言「本单本物料至少有 1 条扣减流水」。可是
     * <pre>
     *   单据明细申领 30，流水只有 -1（曾有一次错误消费只扣了 1），状态却是 2
     * </pre>
     * "有流水"成立 → 会被当成幂等 ACK 掉 → 30 里的 29 永久少扣、无人知晓。
     * 所以判据升级为「Σ|流水 quantity| == 单据明细 quantity 合计」，
     * 与压测验收断言（单据数 == 流水数 == 库存扣减量）同口径。
     */
    @Test
    public void testDeduct_deductedStatusButLogQuantityMismatch_throws() {
        insertStock(1L, 5L, "100");
        // 明细申领 30，但库里只有一条 -1 的流水（模型"错误消费只扣了 1"的现场）
        Long requisitionId = insertRequisition("REQ-PARTIAL-1", 1L, RequisitionStatusEnum.DEDUCTED, 5L, "30");
        stockLogMapper.insert(RequisitionDeductLocalTransactionService.buildDeductLog(
                "REQ-PARTIAL-1", 1L, 5L, new BigDecimal("1"), new BigDecimal("99")));

        IllegalStateException ex = assertThrowsIllegalState(() ->
                        transactionService.deduct(message("REQ-PARTIAL-1", requisitionId, 1L, item(5L, "30"))),
                "流水合计与明细数量不一致 = 账不平，必须抛异常而不是当成幂等 ACK");

        assertTrueContains(ex.getMessage(), "账不平");
        assertTrueContains(ex.getMessage(), "REQ-PARTIAL-1");

        // 不得"顺手补扣"（补扣是对账 Job 的职责），现场保持原样
        assertQty("100", stockOf(1L, 5L).getAvailableQty(), "幂等校验失败不得改动库存");
        assertEquals(1, stockLogMapper.selectListByProjectIdAndMaterialId(1L, 5L).size(),
                "幂等校验失败不得改动流水");
    }

    // ================================================================================
    // C3：单据不存在 → 抛异常（重投/死信），不得静默丢弃一条扣减消息
    // ================================================================================

    @Test
    public void testDeduct_requisitionMissing_throwsInsteadOfSilentDrop() {
        insertStock(1L, 3L, "100");
        // 故意传一个不存在的 id（模拟消息里的 requisitionId 与库不一致 / 单据被物理删除）
        IllegalStateException ex = assertThrowsIllegalState(() ->
                        transactionService.deduct(message("REQ-GHOST-1", 999999L, 1L, item(3L, "30"))),
                "单据查不到时静默 ACK 会丢一条扣减消息（流水永远不写），必须抛异常让它在死信里现身");

        assertTrueContains(ex.getMessage(), "REQ-GHOST-1");
        // 不得因为查不到单据就"顺手把库存扣了"
        assertQty("100", stockOf(1L, 3L).getAvailableQty(), "单据不存在时不得扣库存");
        assertEquals(0, stockLogMapper.selectListByProjectIdAndMaterialId(1L, 3L).size(),
                "单据不存在时不得写流水");
    }

    // ================================================================================
    // C4：消息缺 requisitionId / 明细为空 → 抛异常（不得绕过整单闸门、也不得被当"流水齐全"放行）
    // ================================================================================

    @Test
    public void testDeduct_missingRequisitionId_rejected() {
        insertStock(1L, 4L, "100");
        insertRequisition("REQ-NO-ID", 1L, RequisitionStatusEnum.SUBMITTED, 4L, "30");

        IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> transactionService.deduct(message("REQ-NO-ID", null, 1L, item(4L, "30"))),
                "扣减消息必须带 requisitionId：缺了它整单幂等闸门失效，行级闸门又依赖流水表路由，"
                        + "正是压测里 3390 单只扣 1 单的结构性隐患");

        assertTrueContains(ex.getMessage(), "requisitionId");
        assertQty("100", stockOf(1L, 4L).getAvailableQty());
    }

    /**
     * C4b：**明细为空 + 单据已扣减** → 必须抛错，不能被当成「流水齐全（0 行当然齐全）」放行
     *
     * 这是"空明细被幂等闸门静默 ACK"的回归锁：一条本该扣库存的消息会被白白丢掉。
     */
    @Test
    public void testDeduct_emptyItems_rejectedNotSilentlyAcked() {
        insertStock(1L, 6L, "100");
        Long requisitionId = insertRequisition("REQ-EMPTY-ITEMS", 1L, RequisitionStatusEnum.DEDUCTED, 6L, "30");
        RequisitionDeductMessage emptyItems = RequisitionDeductMessage.builder()
                .reqNo("REQ-EMPTY-ITEMS").requisitionId(requisitionId).projectId(1L)
                .items(List.of()).build();

        IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> transactionService.deduct(emptyItems),
                "明细为空必须在任何分支之前拦住：否则会被幂等闸门当作『流水齐全』静默 ACK，消息白丢");
        assertTrueContains(ex.getMessage(), "明细");
    }

    // ================================================================================
    // helper
    // ================================================================================

    private RequisitionDeductMessage message(String reqNo, Long requisitionId, Long projectId,
                                             RequisitionDeductMessage.Item item) {
        return RequisitionDeductMessage.builder()
                .reqNo(reqNo).requisitionId(requisitionId).projectId(projectId)
                .items(List.of(item)).build();
    }

    private RequisitionDeductMessage.Item item(Long materialId, String qty) {
        return RequisitionDeductMessage.Item.builder()
                .materialId(materialId).quantity(new BigDecimal(qty)).build();
    }

    private void insertStock(Long projectId, Long materialId, String qty) {
        materialStockMapper.insert(MaterialStockDO.builder()
                .projectId(projectId).materialId(materialId)
                .availableQty(new BigDecimal(qty)).lockedQty(BigDecimal.ZERO).version(0)
                .build());
    }

    private Long insertRequisition(String reqNo, Long projectId, RequisitionStatusEnum status) {
        return insertRequisition(reqNo, projectId, status, null, null);
    }

    /**
     * 造一张申领单（可选同时造 1 行明细）
     *
     * <p>明细行是必需的：修复后的幂等校验以 `bc_requisition_item.quantity` 为权威口径
     * （见 {@code RequisitionDeductTransactionService#verifyAlreadyDeducted}），
     * 没有明细的单据会被判为「数据不完整」而抛错——这正是想让调用方看见的情况。
     *
     * @param materialId 明细物料（null = 不造明细）
     * @param quantity   明细数量（null = 不造明细）
     */
    private Long insertRequisition(String reqNo, Long projectId, RequisitionStatusEnum status,
                                   Long materialId, String quantity) {
        RequisitionDO requisition = RequisitionDO.builder()
                .reqNo(reqNo).projectId(projectId).applicantUserId(1L)
                .status(status.getStatus()).approvalStatus(-1)
                .build();
        requisitionMapper.insert(requisition);
        if (materialId != null) {
            requisitionItemMapper.insert(RequisitionItemDO.builder()
                    .requisitionId(requisition.getId())
                    .materialId(materialId)
                    .quantity(new BigDecimal(quantity))
                    .returnedQty(BigDecimal.ZERO)
                    .build());
        }
        return requisition.getId();
    }

    private MaterialStockDO stockOf(Long projectId, Long materialId) {
        return materialStockMapper.selectByProjectIdAndMaterialId(projectId, materialId);
    }

    private IllegalStateException assertThrowsIllegalState(Runnable runnable, String message) {
        // 允许抛出 IllegalStateException 的子类（当前实现直接抛 IllegalStateException）
        return org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, runnable::run, message);
    }

    private void assertTrueContains(String actual, String expectedFragment) {
        org.junit.jupiter.api.Assertions.assertTrue(actual != null && actual.contains(expectedFragment),
                "期望包含「" + expectedFragment + "」，实际：" + actual);
    }

    private void assertQty(String expected, BigDecimal actual) {
        assertQty(expected, actual, null);
    }

    private void assertQty(String expected, BigDecimal actual, String message) {
        org.junit.jupiter.api.Assertions.assertNotNull(actual, message == null ? "数量不应为 null" : message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + " ") + "期望 " + expected + " 实际 " + actual);
    }

}
