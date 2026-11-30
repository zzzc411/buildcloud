package com.buildcloud.report.service.summary;

import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.material.api.report.MaterialReportApi;
import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO;
import com.buildcloud.project.api.report.ProjectReportApi;
import com.buildcloud.project.api.report.dto.PaymentReportRowDTO;
import com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import com.buildcloud.report.controller.admin.summary.vo.DashboardRespVO;
import com.buildcloud.report.controller.admin.summary.vo.MaterialConsumeSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.PaymentSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.ProjectCostSummaryRespVO;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 三类汇总 + 看板聚合（spec v1.2 §5.4「项目成本汇总、材料消耗汇总、收付款汇总 + 看板聚合」）
 *
 * ========== 数据来源（**不直连别人的库**，AGENTS R-2 精神） ==========
 *
 * | 汇总 | 数据源 | 方式 |
 * | --- | --- | --- |
 * | 项目成本 | project 服务 bc_project_cost | {@link ProjectReportApi} 游标分批 |
 * | 材料消耗 | material 服务 bc_stock_log | {@link MaterialReportApi} 游标分批 |
 * | 收付款 | project 服务 bc_contract_payment_record | {@link ProjectReportApi} 游标分批 |
 *
 * **聚合在报表域做**（不是让数据源返回 SUM）：看板需要"按类型 / 按项目"多维度，
 * 若每个维度都让数据源算，project/material 的 RPC 契约会被报表语义绑架，
 * 且口径散落两处（见 ProjectReportApi 类注释的 A/B 对比）。
 *
 * ========== 流式聚合（**不把明细全部读进内存**） ==========
 *
 * 每个汇总都走"分批拉 → 累加到 Map → 丢弃本批"的形态，堆占用 = 分批大小 + 聚合 Map 大小。
 * 聚合 Map 的 key 是**维度值**（成本类型 / 项目 / 物料），基数天然很小（几十到几千），
 * 与明细行数无关。所以百万行汇总也是安全的——这与导出走的是同一条流式思路。
 *
 * ========== 精度口径（最容易出错、也最容易被审计挑战的一点） ==========
 *
 * 金额一律 {@link BigDecimal}，**全程不出现 double/float**；求和用 {@code BigDecimal.add}。
 * 输出统一 {@code setScale(2, HALF_UP)}（分）。数量（材料）保留 4 位小数（与 DDL decimal(18,4) 一致）。
 * **不做"先四舍五入再相加"**：那样 1000 行各 0.005 会变成 1000 × 0.01 = 10 而不是 5。
 * 顺序必须是"先按原始精度累加，最后再按展示精度取整"。
 *
 * @author buildcloud
 */
@Service
@Slf4j
public class ReportSummaryServiceImpl implements ReportSummaryService {

    /**
     * 金额展示精度（分）
     */
    static final int AMOUNT_SCALE = 2;

    /**
     * 数量展示精度（与 bc_stock_log.quantity decimal(18,4) 一致）
     */
    static final int QUANTITY_SCALE = 4;

    @Resource
    private ProjectReportApi projectReportApi;

    @Resource
    private MaterialReportApi materialReportApi;

    @Resource
    private ReportJobProperties reportJobProperties;

    // ==================================================================================
    // 一、项目成本汇总
    // ==================================================================================

    @Override
    public ProjectCostSummaryRespVO summaryProjectCost(SummaryQuery query) {
        checkQuery(query);
        Map<Integer, ProjectCostSummaryRespVO.Item> byType = new LinkedHashMap<>();
        Map<Long, BigDecimal> byProject = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        long rows = 0;

        ReportQueryCondDTO cond = new ReportQueryCondDTO();
        cond.setProjectId(query.getProjectId());
        cond.setBeginTime(query.getBeginTime());
        cond.setEndTime(query.getEndTime());
        List<ProjectCostReportRowDTO> batch;
        do {
            batch = fetchProjectCost(cond);
            for (ProjectCostReportRowDTO row : batch) {
                BigDecimal amount = row.getAmount() == null ? BigDecimal.ZERO : row.getAmount();
                // 按成本类型累加（同类型合并，金额原始精度）
                byType.computeIfAbsent(row.getCostType(), key -> new ProjectCostSummaryRespVO.Item())
                        .add(amount);
                // 按项目累加（项目维度是看板的下钻口径）
                byProject.merge(row.getProjectId(), amount, BigDecimal::add);
                total = total.add(amount);
                cond.setLastCreateTime(row.getUpdateTime());
                cond.setLastId(row.getId());
                rows++;
            }
        } while (!batch.isEmpty() && batch.size() >= effectiveBatchSize());

        ProjectCostSummaryRespVO resp = new ProjectCostSummaryRespVO();
        resp.setTotalAmount(scale(total));
        resp.setRowCount(rows);
        resp.setItems(new ArrayList<>());
        for (Map.Entry<Integer, ProjectCostSummaryRespVO.Item> entry : byType.entrySet()) {
            ProjectCostSummaryRespVO.Item item = entry.getValue();
            item.setCostType(entry.getKey());
            item.setCostTypeName(costTypeName(entry.getKey()));
            resp.getItems().add(item);
        }
        resp.setByProject(new ArrayList<>());
        for (Map.Entry<Long, BigDecimal> entry : byProject.entrySet()) {
            ProjectCostSummaryRespVO.ProjectAmount item = new ProjectCostSummaryRespVO.ProjectAmount();
            item.setProjectId(entry.getKey());
            item.setAmount(scale(entry.getValue()));
            resp.getByProject().add(item);
        }
        log.info("[summaryProjectCost][rows={} total={} projectId={}]", rows, resp.getTotalAmount(), query.getProjectId());
        return resp;
    }

    private List<ProjectCostReportRowDTO> fetchProjectCost(ReportQueryCondDTO cond) {
        cond.setLimit(effectiveBatchSize());
        CommonResult<List<ProjectCostReportRowDTO>> result = projectReportApi.getProjectCostPage(cond);
        return unwrap(result);
    }

    // ==================================================================================
    // 二、材料消耗汇总
    // ==================================================================================

    @Override
    public MaterialConsumeSummaryRespVO summaryMaterialConsume(SummaryQuery query) {
        checkQuery(query);
        Map<Long, MaterialConsumeSummaryRespVO.Item> byMaterial = new LinkedHashMap<>();
        Map<Long, BigDecimal> byProject = new LinkedHashMap<>();
        BigDecimal consumeTotal = BigDecimal.ZERO;
        BigDecimal reversedTotal = BigDecimal.ZERO;
        long rows = 0;

        MaterialConsumeQueryCondDTO cond = new MaterialConsumeQueryCondDTO();
        cond.setProjectId(query.getProjectId());
        cond.setMaterialId(query.getMaterialId());
        cond.setBeginTime(query.getBeginTime());
        cond.setEndTime(query.getEndTime());
        List<MaterialConsumeReportRowDTO> batch;
        do {
            cond.setLimit(effectiveBatchSize());
            batch = unwrap(materialReportApi.getMaterialConsumePage(cond));
            for (MaterialConsumeReportRowDTO row : batch) {
                BigDecimal quantity = row.getQuantity() == null ? BigDecimal.ZERO : row.getQuantity();
                // 口径：quantity **带符号**（申领扣减为负、冲正为正，见 StockLogDO 字段口径）。
                // 消耗量 = -Σquantity（取反成正数消耗）；冲正单独统计，便于看出"退了多少"。
                BigDecimal consume = quantity.negate();
                // 消耗口径（取反成正数）：按物料/按项目下钻与顶部 totalConsume/netConsume 同口径，
                // 这样"各物料之和 == 全局净消耗"恒成立，对账时不需要再解释符号。
                // （直接累加带符号 quantity 得到的是"存量净变动"，与消耗口径互为相反数——
                //   两种口径混用是最容易出的报表错，故这里统一成消耗口径。）
                byMaterial.computeIfAbsent(row.getMaterialId(), key -> new MaterialConsumeSummaryRespVO.Item())
                        .add(consume);
                byProject.merge(row.getProjectId(), consume, BigDecimal::add);
                if (row.getBizType() != null && row.getBizType() == 4) {
                    // 冲回量口径：流水 quantity 为**正**（冲正把扣减补回来），直接累加即得冲回总量
                    reversedTotal = reversedTotal.add(quantity);
                } else {
                    consumeTotal = consumeTotal.add(consume);
                }
                cond.setLastCreateTime(row.getCreateTime());
                cond.setLastId(row.getId());
                rows++;
            }
        } while (!batch.isEmpty() && batch.size() >= effectiveBatchSize());

        MaterialConsumeSummaryRespVO resp = new MaterialConsumeSummaryRespVO();
        resp.setTotalConsume(scaleQuantity(consumeTotal));
        resp.setTotalReversed(scaleQuantity(reversedTotal));
        resp.setNetConsume(scaleQuantity(consumeTotal.subtract(reversedTotal.abs())));
        resp.setRowCount(rows);
        resp.setItems(new ArrayList<>());
        for (Map.Entry<Long, MaterialConsumeSummaryRespVO.Item> entry : byMaterial.entrySet()) {
            MaterialConsumeSummaryRespVO.Item item = entry.getValue();
            item.setMaterialId(entry.getKey());
            resp.getItems().add(item);
        }
        resp.setByProject(new ArrayList<>());
        for (Map.Entry<Long, BigDecimal> entry : byProject.entrySet()) {
            MaterialConsumeSummaryRespVO.ProjectQuantity item = new MaterialConsumeSummaryRespVO.ProjectQuantity();
            item.setProjectId(entry.getKey());
            item.setQuantity(scaleQuantity(entry.getValue()));
            resp.getByProject().add(item);
        }
        log.info("[summaryMaterialConsume][rows={} consume={} reversed={} projectId={}]",
                rows, resp.getTotalConsume(), resp.getTotalReversed(), query.getProjectId());
        return resp;
    }

    // ==================================================================================
    // 三、收付款汇总
    // ==================================================================================

    @Override
    public PaymentSummaryRespVO summaryPayment(SummaryQuery query) {
        checkQuery(query);
        BigDecimal receipt = BigDecimal.ZERO;
        BigDecimal payment = BigDecimal.ZERO;
        Map<Long, PaymentSummaryRespVO.ProjectAmount> byProject = new LinkedHashMap<>();
        long rows = 0;

        ReportQueryCondDTO cond = new ReportQueryCondDTO();
        cond.setProjectId(query.getProjectId());
        cond.setBizType(query.getBizType());
        cond.setBeginTime(query.getBeginTime());
        cond.setEndTime(query.getEndTime());
        List<PaymentReportRowDTO> batch;
        do {
            cond.setLimit(effectiveBatchSize());
            batch = unwrap(projectReportApi.getPaymentPage(cond));
            for (PaymentReportRowDTO row : batch) {
                BigDecimal amount = row.getAmount() == null ? BigDecimal.ZERO : row.getAmount();
                // 方向由 type 表达（1-收款 2-付款），金额本身是正数——见 PaymentReportRowDTO 类注释
                if (row.getType() != null && row.getType() == 2) {
                    payment = payment.add(amount);
                } else {
                    receipt = receipt.add(amount);
                }
                PaymentSummaryRespVO.ProjectAmount item = byProject.computeIfAbsent(row.getProjectId(),
                        key -> {
                            PaymentSummaryRespVO.ProjectAmount created = new PaymentSummaryRespVO.ProjectAmount();
                            created.setProjectId(key);
                            created.setReceiptAmount(BigDecimal.ZERO);
                            created.setPaymentAmount(BigDecimal.ZERO);
                            return created;
                        });
                if (row.getType() != null && row.getType() == 2) {
                    item.setPaymentAmount(item.getPaymentAmount().add(amount));
                } else {
                    item.setReceiptAmount(item.getReceiptAmount().add(amount));
                }
                cond.setLastCreateTime(row.getCreateTime());
                cond.setLastId(row.getId());
                rows++;
            }
        } while (!batch.isEmpty() && batch.size() >= effectiveBatchSize());

        PaymentSummaryRespVO resp = new PaymentSummaryRespVO();
        resp.setReceiptAmount(scale(receipt));
        resp.setPaymentAmount(scale(payment));
        // 净流入 = 收款 - 付款（可负，前端按正负上色）
        resp.setNetAmount(scale(receipt.subtract(payment)));
        resp.setRowCount(rows);
        resp.setByProject(new ArrayList<>(byProject.values()));
        for (PaymentSummaryRespVO.ProjectAmount item : resp.getByProject()) {
            item.setReceiptAmount(scale(item.getReceiptAmount()));
            item.setPaymentAmount(scale(item.getPaymentAmount()));
        }
        log.info("[summaryPayment][rows={} receipt={} payment={}]", rows, resp.getReceiptAmount(), resp.getPaymentAmount());
        return resp;
    }

    // ==================================================================================
    // 四、看板聚合
    // ==================================================================================

    @Override
    public DashboardRespVO dashboard(SummaryQuery query) {
        checkQuery(query);
        DashboardRespVO resp = new DashboardRespVO();
        // 串行调用而不是并行：三个汇总各自已经流式拉取数据源，
        // 并行只会把数据源的压力在瞬时放大 3 倍（且三者都打 project 服务，本机线程池省不了多少）。
        resp.setProjectCost(summaryProjectCost(query));
        resp.setMaterialConsume(summaryMaterialConsume(query));
        resp.setPayment(summaryPayment(query));

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("projectCostTotal", resp.getProjectCost().getTotalAmount());
        metrics.put("materialNetConsume", resp.getMaterialConsume().getNetConsume());
        metrics.put("paymentReceiptTotal", resp.getPayment().getReceiptAmount());
        metrics.put("paymentPaymentTotal", resp.getPayment().getPaymentAmount());
        metrics.put("paymentNet", resp.getPayment().getNetAmount());
        // 成本净额 - 收款 = 该期间"还没收回来的钱"（正向为垫资），这是看板上最常被问到的一个口径
        metrics.put("costVsReceiptGap", resp.getProjectCost().getTotalAmount()
                .subtract(resp.getPayment().getReceiptAmount()));
        resp.setMetrics(metrics);
        resp.setGeneratedAt(LocalDateTime.now());
        return resp;
    }

    // ==================================================================================
    // 工具
    // ==================================================================================

    /**
     * 校验查询条件（时间区间倒挂 = 参数非法）
     *
     * @param query 条件
     */
    static void checkQuery(SummaryQuery query) {
        if (query == null) {
            return;
        }
        if (query.getBeginTime() != null && query.getEndTime() != null
                && query.getBeginTime().isAfter(query.getEndTime())) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_SUMMARY_PARAM_INVALID);
        }
    }

    /**
     * 解包 RPC 响应（失败必须抛，不能吞成"没有数据"）
     *
     * @param result 响应
     * @param <T>    行类型
     * @return 行列表（永不为 null）
     */
    <T> List<T> unwrap(CommonResult<List<T>> result) {
        if (result == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_EMPTY);
        }
        if (!CommonResult.isSuccess(result.getCode())) {
            log.error("[unwrap][汇总数据源返回失败 code={} msg={}]", result.getCode(), result.getMsg());
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_FAIL);
        }
        return result.getData() == null ? new ArrayList<>() : result.getData();
    }

    /**
     * 生效的批量大小（与导出共用同一配置，避免"导出 5000、汇总 100"这类不一致）
     *
     * @return 批量大小
     */
    int effectiveBatchSize() {
        return Math.max(1, reportJobProperties.getBatchSize());
    }

    /**
     * 金额取整（**只在最后一步做**，见类注释精度口径）
     *
     * @param value 原始值
     * @return 两位小数
     */
    static BigDecimal scale(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 数量取整（4 位小数，与 DDL 一致）
     *
     * @param value 原始值
     * @return 四位小数
     */
    static BigDecimal scaleQuantity(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(QUANTITY_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 成本类型 → 中文（与 project 的 ProjectCostTypeEnum 口径一致；未知值原样输出数字）
     *
     * @param costType 类型
     * @return 中文名
     */
    static String costTypeName(Integer costType) {
        if (costType == null) {
            return "";
        }
        switch (costType) {
            case 1:
                return "材料成本";
            case 2:
                return "人工";
            case 3:
                return "机械";
            case 4:
                return "分包";
            case 5:
                return "其他";
            default:
                return String.valueOf(costType);
        }
    }

}
