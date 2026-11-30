package com.buildcloud.report.controller.admin.summary.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 管理后台 - 收付款汇总 Response VO
 *
 * ========== 口径 ==========
 *
 * - {@link #receiptAmount}：收款合计（收付款流水 type=1 的金额之和）；
 * - {@link #paymentAmount}：付款合计（type=2）；
 * - {@link #netAmount}：净流入 = 收款 - 付款（**可为负**；前端按正负着色，不要取绝对值）。
 *
 * 金额一律两位小数。逐笔明细见 {@code bc_contract_payment_record}，
 * 本 VO 只给出与明细**可对账**的合计（单测里"汇总 == 明细之和"是硬断言）。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 收付款汇总 Response VO")
@Data
public class PaymentSummaryRespVO {

    @Schema(description = "收款合计（元）", requiredMode = Schema.RequiredMode.REQUIRED, example = "5000000.00")
    private BigDecimal receiptAmount;

    @Schema(description = "付款合计（元）", requiredMode = Schema.RequiredMode.REQUIRED, example = "3000000.00")
    private BigDecimal paymentAmount;

    @Schema(description = "净流入 = 收款 - 付款（可负）", requiredMode = Schema.RequiredMode.REQUIRED,
            example = "2000000.00")
    private BigDecimal netAmount;

    @Schema(description = "参与汇总的流水行数", example = "12")
    private Long rowCount;

    @Schema(description = "按项目的收付汇总")
    private List<ProjectAmount> byProject;

    /**
     * 按项目的收付汇总项
     */
    @Schema(description = "项目收付汇总项")
    @Data
    public static class ProjectAmount {

        @Schema(description = "项目编号（合同未挂项目时为空）", example = "1")
        private Long projectId;

        @Schema(description = "收款合计（元）", example = "3000000.00")
        private BigDecimal receiptAmount;

        @Schema(description = "付款合计（元）", example = "1000000.00")
        private BigDecimal paymentAmount;
    }

}
