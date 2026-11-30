package com.buildcloud.report.controller.admin.summary.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 管理后台 - 材料消耗汇总 Response VO
 *
 * ========== 三个口径的区别（业务方最常问的问题，这里钉死） ==========
 *
 * | 字段 | 含义 | 计算 |
 * | --- | --- | --- |
 * | {@link #totalConsume} | **申领扣减总量**（不含冲回） | -Σ(quantity where biz_type=2) |
 * | {@link #totalReversed} | **冲回总量**（退料/冲正） | Σ(quantity where biz_type=4) |
 * | {@link #netConsume} | **净消耗**（= 扣减 - 冲回） | totalConsume - totalReversed |
 *
 * 为什么要分开三个而不是只给一个净消耗：工地上"领了 100 吨、退了 20 吨"和"领了 80 吨、退了 0 吨"
 * 净消耗一样，但材料管理关注的点完全不同（前者说明计划/损耗有问题）。只给净数会掩盖这个信号。
 *
 * 数量精度 4 位小数（与 bc_stock_log.quantity decimal(18,4) 一致）。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 材料消耗汇总 Response VO")
@Data
public class MaterialConsumeSummaryRespVO {

    @Schema(description = "申领扣减总量（不含冲回）", requiredMode = Schema.RequiredMode.REQUIRED,
            example = "100.0000")
    private BigDecimal totalConsume;

    @Schema(description = "冲回总量（退料/冲正）", requiredMode = Schema.RequiredMode.REQUIRED, example = "20.0000")
    private BigDecimal totalReversed;

    @Schema(description = "净消耗 = 扣减 - 冲回", requiredMode = Schema.RequiredMode.REQUIRED, example = "80.0000")
    private BigDecimal netConsume;

    @Schema(description = "参与汇总的明细行数", example = "340")
    private Long rowCount;

    @Schema(description = "按物料的汇总")
    private List<Item> items;

    @Schema(description = "按项目的汇总")
    private List<ProjectQuantity> byProject;

    /**
     * 按物料的汇总项
     */
    @Schema(description = "物料消耗汇总项")
    @Data
    public static class Item {

        @Schema(description = "物料编号", example = "1")
        private Long materialId;

        @Schema(description = "净消耗量", example = "8.0000")
        private BigDecimal quantity = BigDecimal.ZERO;

        /**
         * 累加净消耗（不取整，最后统一 scale）
         *
         * @param delta 增量
         */
        public void add(BigDecimal delta) {
            this.quantity = this.quantity.add(delta == null ? BigDecimal.ZERO : delta);
        }
    }

    /**
     * 按项目的汇总项
     */
    @Schema(description = "项目消耗汇总项")
    @Data
    public static class ProjectQuantity {

        @Schema(description = "项目编号", example = "1")
        private Long projectId;

        @Schema(description = "净消耗量", example = "80.0000")
        private BigDecimal quantity;
    }

}
