package com.buildcloud.report.service.export;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.report.controller.admin.summary.vo.MaterialConsumeSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.PaymentSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.ProjectCostSummaryRespVO;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.service.summary.ReportSummaryService;
import com.buildcloud.report.service.summary.ReportSummaryServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 汇总口径单测：**汇总数字必须等于明细之和**（任务书 ⑤ 第三条验收）
 *
 * ========== 为什么这条单测是本 Phase 最该有的 ==========
 *
 * 报表域最致命的缺陷不是"报错"，而是"数字看起来合理但就是不对"。
 * 这类缺陷在接口层面完全看不出来（HTTP 200、字段齐全、两位小数），只能靠
 * "造 N 条已知明细 → 断言汇总 == 手工求和"钉住。
 *
 * 本类**不连 project / material 的库**，用 Mock 的 RPC 客户端返回手工构造的明细——
 * 这正好也证明了架构约束生效：报表域只依赖 RPC 契约，与数据源库表无关。
 *
 * 覆盖的四种口径陷阱：
 * 1. **符号方向**：材料流水的 quantity 负数代表消耗，汇总必须取反；
 * 2. **精度口径**：多行 0.005 必须"先加后舍"，不是"先舍后加"（差一倍）；
 * 3. **方向拆分**：收付款必须按 type 拆成收/付两侧，不能只给净额；
 * 4. **RPC 失败不能当空数据**：否则报表显示 0，比报错更危险。
 *
 * @author buildcloud
 */
public class ReportSummaryServiceImplTest {

    private static final int BATCH = 2;

    /**
     * 构造被测服务（手工注入依赖，不起 Spring 容器：本类只测纯聚合逻辑）
     */
    private ReportSummaryServiceImpl newService(ProjectReportApiStub projectStub, MaterialReportApiStub materialStub) {
        ReportSummaryServiceImpl service = new ReportSummaryServiceImpl();
        ReflectionTestUtils.setField(service, "projectReportApi", projectStub);
        ReflectionTestUtils.setField(service, "materialReportApi", materialStub);
        com.buildcloud.report.framework.job.config.ReportJobProperties properties =
                new com.buildcloud.report.framework.job.config.ReportJobProperties();
        properties.setBatchSize(BATCH);
        ReflectionTestUtils.setField(service, "reportJobProperties", properties);
        return service;
    }

    // ========== 一、项目成本：汇总 == 明细之和 ==========

    @Test
    @DisplayName("项目成本：3 条明细 → 总额 = 明细之和，按类型与按项目分别对得上")
    public void testProjectCost_sumEqualsDetail() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.costs = Arrays.asList(
                row(1L, 100L, 1, "100.00"),
                row(2L, 100L, 2, "250.50"),
                row(3L, 200L, 1, "49.50"));
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        ProjectCostSummaryRespVO resp = service.summaryProjectCost(new ReportSummaryService.SummaryQuery());

        // 总额 = 100.00 + 250.50 + 49.50 = 400.00
        assertEquals(0, new BigDecimal("400.00").compareTo(resp.getTotalAmount()));
        assertEquals(3L, resp.getRowCount());
        // 按类型：材料成本(1) = 100.00+49.50 = 149.50；人工(2) = 250.50
        BigDecimal material = findTypeAmount(resp, 1);
        BigDecimal labor = findTypeAmount(resp, 2);
        assertEquals(0, new BigDecimal("149.50").compareTo(material), "材料成本应为明细之和");
        assertEquals(0, new BigDecimal("250.50").compareTo(labor));
        // 交叉校验：各类型之和 == 总额（保证没有漏行/重复行）
        assertEquals(0, resp.getTotalAmount().compareTo(material.add(labor)));
        // 按项目：100 号项目 = 350.50、200 号项目 = 49.50
        assertEquals(0, new BigDecimal("350.50").compareTo(findProjectAmount(resp, 100L)));
        assertEquals(0, new BigDecimal("49.50").compareTo(findProjectAmount(resp, 200L)));
    }

    @Test
    @DisplayName("项目成本：多层分批（batchSize=2，3 行）不漏行不重复")
    public void testProjectCost_multiBatch_noLostNoDuplicate() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.costs = Arrays.asList(
                row(1L, 100L, 1, "10.00"),
                row(2L, 100L, 1, "20.00"),
                row(3L, 100L, 1, "30.00"),
                row(4L, 100L, 1, "40.00"),
                row(5L, 100L, 1, "50.00"));
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        ProjectCostSummaryRespVO resp = service.summaryProjectCost(new ReportSummaryService.SummaryQuery());

        assertEquals(0, new BigDecimal("150.00").compareTo(resp.getTotalAmount()),
                "分批聚合必须与一次性求和一致（游标推进正确）");
        assertEquals(5L, resp.getRowCount());
        // 分页调用次数：5 行 / 每批 2 = 3 次（第 3 次不足一批即结束）
        assertEquals(3, stub.callCount, "应按批拉取而不是一次性拉全量");
    }

    // ========== 二、精度口径 ==========

    @Test
    @DisplayName("精度：多行 0.005 必须『先加后舍』（1000 行 → 5.00，不是 10.00）")
    public void testProjectCost_precision_addThenRound() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        List<com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO> rows = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            rows.add(row((long) (i + 1), 100L, 1, "0.005"));
        }
        stub.costs = rows;
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        ProjectCostSummaryRespVO resp = service.summaryProjectCost(new ReportSummaryService.SummaryQuery());

        // 10 × 0.005 = 0.05 → 保留两位 = 0.05；若每行先舍成 0.01 会得到 0.10
        assertEquals(0, new BigDecimal("0.05").compareTo(resp.getTotalAmount()),
                "必须先按原始精度累加、最后取整；逐行取整会让总额翻倍");
    }

    // ========== 三、材料消耗：符号口径 ==========

    @Test
    @DisplayName("材料消耗：扣减(负)取反成消耗，冲正(正)单独统计，净消耗 = 扣减 - 冲回")
    public void testMaterialConsume_signAndReversal() {
        MaterialReportApiStub stub = new MaterialReportApiStub();
        stub.rows = Arrays.asList(
                materialRow(1L, 100L, 10L, 2, "-30.0000"),
                materialRow(2L, 100L, 10L, 2, "-50.0000"),
                materialRow(3L, 100L, 10L, 4, "20.0000"));
        ReportSummaryServiceImpl service = newService(new ProjectReportApiStub(), stub);

        MaterialConsumeSummaryRespVO resp = service.summaryMaterialConsume(new ReportSummaryService.SummaryQuery());

        assertEquals(0, new BigDecimal("80.0000").compareTo(resp.getTotalConsume()), "扣减总量 = 30+50");
        assertEquals(0, new BigDecimal("20.0000").compareTo(resp.getTotalReversed()), "冲回总量 = 20");
        assertEquals(0, new BigDecimal("60.0000").compareTo(resp.getNetConsume()), "净消耗 = 80-20");
        assertEquals(3L, resp.getRowCount());
        // 按物料：**消耗口径**（与顶部 totalConsume/netConsume 同一口径）= 30 + 50 - 20 = 60。
        // 之所以统一成消耗口径而不是"存量净量"（-60）：报表是给人看的，
        // "这个项目/这个物料消耗了 60" 才符合业务语言；而"库存净变动 -60"是仓储口径，
        // 两者互为相反数，混用是最常见的报表错。下面第二条断言就是在钉"口径一致"。
        assertEquals(0, new BigDecimal("60.0000").compareTo(resp.getItems().get(0).getQuantity()),
                "按物料下钻 = 30 + 50 - 20 = 60（消耗口径）");
        assertEquals(0, resp.getNetConsume().compareTo(resp.getItems().get(0).getQuantity()),
                "按物料之和必须等于全局净消耗（维度对账不丢行）");
        assertEquals(0, resp.getNetConsume().compareTo(resp.getByProject().get(0).getQuantity()),
                "按项目之和同样等于全局净消耗");
    }

    // ========== 四、收付款：方向拆分 ==========

    @Test
    @DisplayName("收付款：收款 / 付款分别求和，净额 = 收 - 付（可为负）")
    public void testPayment_splitByDirection() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.payments = Arrays.asList(
                paymentRow(1L, 500L, 100L, 1, "5000000.00"),
                paymentRow(2L, 500L, 100L, 2, "3000000.00"),
                paymentRow(3L, 501L, 200L, 2, "500000.00"));
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        PaymentSummaryRespVO resp = service.summaryPayment(new ReportSummaryService.SummaryQuery());

        assertEquals(0, new BigDecimal("5000000.00").compareTo(resp.getReceiptAmount()));
        assertEquals(0, new BigDecimal("3500000.00").compareTo(resp.getPaymentAmount()),
                "付款合计 = 3000000 + 500000");
        assertEquals(0, new BigDecimal("1500000.00").compareTo(resp.getNetAmount()));
        assertEquals(3L, resp.getRowCount());
        // 按项目：100 号项目收 500 万 / 付 300 万
        assertEquals(0, new BigDecimal("3000000.00").compareTo(findProjectPayment(resp, 100L).getPaymentAmount()));
    }

    @Test
    @DisplayName("收付款：付款大于收款时净额为负（不能取绝对值掩盖）")
    public void testPayment_negativeNet() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.payments = Arrays.asList(
                paymentRow(1L, 500L, 100L, 1, "100.00"),
                paymentRow(2L, 500L, 100L, 2, "300.00"));
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        PaymentSummaryRespVO resp = service.summaryPayment(new ReportSummaryService.SummaryQuery());

        assertEquals(0, new BigDecimal("-200.00").compareTo(resp.getNetAmount()));
    }

    // ========== 五、失败与边界 ==========

    @Test
    @DisplayName("数据源返回失败码 → 抛业务异常（绝不能当成 0 条明细继续）")
    public void testSummary_rpcFailure_throws() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.failWith = CommonResult.error(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_FAIL.getCode(), "down");
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        ServiceException ex = assertThrows(ServiceException.class,
                () -> service.summaryProjectCost(new ReportSummaryService.SummaryQuery()));
        assertEquals(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_FAIL.getCode(), ex.getCode(),
                "失败必须带错误码，前端/日志才分得清『没数据』与『查不到』");
    }

    @Test
    @DisplayName("空数据 → 三项都是 0，不 NPE")
    public void testEmptySummary_zeroNotException() {
        ReportSummaryServiceImpl service = newService(new ProjectReportApiStub(), new MaterialReportApiStub());

        assertEquals(0, BigDecimal.ZERO.compareTo(service.summaryProjectCost(new ReportSummaryService.SummaryQuery())
                .getTotalAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(service.summaryMaterialConsume(new ReportSummaryService.SummaryQuery())
                .getNetConsume()));
        assertEquals(0, BigDecimal.ZERO.compareTo(service.summaryPayment(new ReportSummaryService.SummaryQuery())
                .getNetAmount()));
    }

    @Test
    @DisplayName("时间区间倒挂 → 参数非法（不能静默查出空结果）")
    public void testBeginAfterEnd_throws() {
        ReportSummaryServiceImpl service = newService(new ProjectReportApiStub(), new MaterialReportApiStub());
        ReportSummaryService.SummaryQuery query = new ReportSummaryService.SummaryQuery();
        query.setBeginTime(LocalDateTime.now());
        query.setEndTime(LocalDateTime.now().minusDays(1));

        ServiceException ex = assertThrows(ServiceException.class, () -> service.summaryPayment(query));
        assertEquals(ErrorCodeConstants.REPORT_SUMMARY_PARAM_INVALID.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("看板聚合：metrics 与三类汇总自洽（同一快照）")
    public void testDashboard_metricsConsistent() {
        ProjectReportApiStub stub = new ProjectReportApiStub();
        stub.costs = Arrays.asList(row(1L, 100L, 1, "1000.00"));
        stub.payments = Arrays.asList(paymentRow(1L, 500L, 100L, 1, "600.00"));
        ReportSummaryServiceImpl service = newService(stub, new MaterialReportApiStub());

        var dashboard = service.dashboard(new ReportSummaryService.SummaryQuery());

        assertEquals(0, new BigDecimal("1000.00").compareTo(dashboard.getProjectCost().getTotalAmount()));
        assertEquals(0, new BigDecimal("600.00").compareTo(dashboard.getPayment().getReceiptAmount()));
        // 成本 - 收款 = 400（垫资口径）
        assertEquals(0, new BigDecimal("400.00").compareTo(
                (BigDecimal) dashboard.getMetrics().get("costVsReceiptGap")));
        assertTrue(dashboard.getGeneratedAt() != null);
    }

    // ========== 工具与桩 ==========

    private static com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO row(
            Long id, Long projectId, Integer costType, String amount) {
        com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO dto =
                new com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO();
        dto.setId(id);
        dto.setProjectId(projectId);
        dto.setCostType(costType);
        dto.setAmount(new BigDecimal(amount));
        dto.setUpdateTime(LocalDateTime.of(2026, 11, 1, 0, 0).plusSeconds(id));
        return dto;
    }

    private static com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO materialRow(
            Long id, Long projectId, Long materialId, Integer bizType, String quantity) {
        com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO dto =
                new com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO();
        dto.setId(id);
        dto.setProjectId(projectId);
        dto.setMaterialId(materialId);
        dto.setBizType(bizType);
        dto.setQuantity(new BigDecimal(quantity));
        dto.setCreateTime(LocalDateTime.of(2026, 11, 1, 0, 0).plusSeconds(id));
        return dto;
    }

    private static com.buildcloud.project.api.report.dto.PaymentReportRowDTO paymentRow(
            Long id, Long contractId, Long projectId, Integer type, String amount) {
        com.buildcloud.project.api.report.dto.PaymentReportRowDTO dto =
                new com.buildcloud.project.api.report.dto.PaymentReportRowDTO();
        dto.setId(id);
        dto.setContractId(contractId);
        dto.setProjectId(projectId);
        dto.setType(type);
        dto.setAmount(new BigDecimal(amount));
        dto.setCreateTime(LocalDateTime.of(2026, 11, 1, 0, 0).plusSeconds(id));
        return dto;
    }

    private static BigDecimal findTypeAmount(ProjectCostSummaryRespVO resp, int costType) {
        return resp.getItems().stream().filter(item -> item.getCostType() == costType)
                .findFirst().orElseThrow().getAmount();
    }

    private static BigDecimal findProjectAmount(ProjectCostSummaryRespVO resp, Long projectId) {
        return resp.getByProject().stream().filter(item -> projectId.equals(item.getProjectId()))
                .findFirst().orElseThrow().getAmount();
    }

    private static PaymentSummaryRespVO.ProjectAmount findProjectPayment(PaymentSummaryRespVO resp, Long projectId) {
        return resp.getByProject().stream().filter(item -> projectId.equals(item.getProjectId()))
                .findFirst().orElseThrow();
    }

    /**
     * project 侧数据源 RPC 的桩（**模拟分页语义**：按 limit 切分，并按游标推进）
     *
     * 这是本类的关键：不是简单地"每次返回同一份数据"，而是真的按
     * {@code (createTime, id)} 游标切片——只有这样才能测出"游标推进漏行/重复"。
     */
    private static class ProjectReportApiStub implements com.buildcloud.project.api.report.ProjectReportApi {

        private List<com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO> costs = new ArrayList<>();

        private List<com.buildcloud.project.api.report.dto.PaymentReportRowDTO> payments = new ArrayList<>();

        private CommonResult<?> failWith;

        private int callCount;

        @Override
        public CommonResult<List<com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO>> getProjectCostPage(
                com.buildcloud.project.api.report.dto.ReportQueryCondDTO cond) {
            callCount++;
            if (failWith != null) {
                return CommonResult.error(failWith.getCode(), failWith.getMsg());
            }
            int limit = cond.effectiveLimit();
            List<com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO> page = new ArrayList<>();
            for (var row : costs) {
                if (cond.getLastCreateTime() == null
                        || row.getUpdateTime().isAfter(cond.getLastCreateTime())
                        || (row.getUpdateTime().isEqual(cond.getLastCreateTime()) && row.getId() > cond.getLastId())) {
                    page.add(row);
                    if (page.size() >= limit) {
                        break;
                    }
                }
            }
            return CommonResult.success(page);
        }

        @Override
        public CommonResult<List<com.buildcloud.project.api.report.dto.PaymentReportRowDTO>> getPaymentPage(
                com.buildcloud.project.api.report.dto.ReportQueryCondDTO cond) {
            callCount++;
            if (failWith != null) {
                return CommonResult.error(failWith.getCode(), failWith.getMsg());
            }
            int limit = cond.effectiveLimit();
            List<com.buildcloud.project.api.report.dto.PaymentReportRowDTO> page = new ArrayList<>();
            for (var row : payments) {
                if (cond.getLastCreateTime() == null
                        || row.getCreateTime().isAfter(cond.getLastCreateTime())
                        || (row.getCreateTime().isEqual(cond.getLastCreateTime()) && row.getId() > cond.getLastId())) {
                    page.add(row);
                    if (page.size() >= limit) {
                        break;
                    }
                }
            }
            return CommonResult.success(page);
        }
    }

    /**
     * material 侧数据源 RPC 的桩
     */
    private static class MaterialReportApiStub implements com.buildcloud.material.api.report.MaterialReportApi {

        private List<com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO> rows = new ArrayList<>();

        @Override
        public CommonResult<List<com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO>>
        getMaterialConsumePage(com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO cond) {
            int limit = cond.effectiveLimit();
            List<com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO> page = new ArrayList<>();
            for (var row : rows) {
                if (cond.getLastCreateTime() == null
                        || row.getCreateTime().isAfter(cond.getLastCreateTime())
                        || (row.getCreateTime().isEqual(cond.getLastCreateTime()) && row.getId() > cond.getLastId())) {
                    page.add(row);
                    if (page.size() >= limit) {
                        break;
                    }
                }
            }
            return CommonResult.success(page);
        }
    }

}
