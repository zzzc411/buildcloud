package com.buildcloud.report.controller.admin.summary.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 管理后台 - 项目成本汇总 Response VO
 *
 * ========== 三个层次为什么一次返回 ==========
 *
 * 看板与"项目成本报表"页都要这三层：总额（大数字）、按成本类型（环形图）、按项目（排行/Top N）。
 * 分三个接口会让前端串行/并行发三次请求，三次之间数据可能不一致（中间有人出库），
 * 用户看到"总额 ≠ 各类型之和"。一次返回、一个快照，天然自洽。
 *
 * 精度：金额一律两位小数（分），Service 侧**先按原始精度累加、最后取整**（见实现类注释）。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 项目成本汇总 Response VO")
@Data
public class ProjectCostSummaryRespVO {

    @Schema(description = "成本总额（元）", requiredMode = Schema.RequiredMode.REQUIRED, example = "1200000.00")
    private BigDecimal totalAmount;

    @Schema(description = "参与汇总的明细行数", example = "12")
    private Long rowCount;

    @Schema(description = "按成本类型的汇总")
    private List<Item> items;

    @Schema(description = "按项目的汇总")
    private List<ProjectAmount> byProject;

    /**
     * 按成本类型的汇总项
     */
    @Schema(description = "成本类型汇总项")
    @Data
    public static class Item {

        @Schema(description = "成本类型：1-材料成本 2-人工 3-机械 4-分包 5-其他", example = "1")
        private Integer costType;

        @Schema(description = "成本类型名称", example = "材料成本")
        private String costTypeName;

        @Schema(description = "金额（元）", example = "100000.00")
        private BigDecimal amount = BigDecimal.ZERO;

        /**
         * 累加金额（**不取整**，保持原始精度，最后统一 scale）
         *
         * 放在 VO 上而不是另建内部类：它是"正在累加的累加器"，与最终字段同结构，
         * 多一个内部类只是多一层映射。取整只在组装返回值时做一次。
         *
         * @param delta 增量
         */
        public void add(BigDecimal delta) {
            this.amount = this.amount.add(delta == null ? BigDecimal.ZERO : delta);
        }
    }

    /**
     * 按项目的汇总项
     */
    @Schema(description = "项目金额汇总项")
    @Data
    public static class ProjectAmount {

        @Schema(description = "项目编号", example = "1")
        private Long projectId;

        @Schema(description = "金额（元）", example = "500000.00")
        private BigDecimal amount;
    }

}
