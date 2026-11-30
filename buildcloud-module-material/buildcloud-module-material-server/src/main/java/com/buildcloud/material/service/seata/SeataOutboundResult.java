package com.buildcloud.material.service.seata;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「出库并回写项目成本」的执行结果（**跨服务全局事务的返回快照**）
 *
 * 为什么要返回一个快照对象而不是 void：
 * 全局事务的正常路径里有 3 类结果需要被观测/断言，缺一个都演示不清楚：
 * <ol>
 *   <li>{@link #amount}：本次出库回写的**材料成本金额**——它同时也是参与方（project 服务）
 *       成本归集的增量。集成测试断言的正是「material 扣了多少、project 加了多少」严格相等；</li>
 *   <li>{@link #availableAfter}：出库后各物料在库的可用量，用于「查询库确认」的回滚断言
 *       （回滚后必须回到出库前的数）；</li>
 *   <li>{@link #globalCommit}：本次全局事务是否提交。失败路径下它是 false，
 *       与异常一起构成"回滚已发生"的证据链。</li>
 * </ol>
 *
 * @author buildcloud
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SeataOutboundResult {

    /**
     * 涉及的申领单编号（全局事务的业务主键）
     */
    private Long requisitionId;

    /**
     * 项目编号（成本归集的目标项目）
     */
    private Long projectId;

    /**
     * 本次出库回写的材料成本金额（元，正数）
     *
     * 口径：Σ(明细数量 × 物料单价)。明细数量取「本次出库量」= quantity - returned_qty；
     * 单价取调用方传入的 unitPrices（当前库存/物料表都没有价格字段，见 SeataOutboundService 注释）。
     */
    private BigDecimal amount;

    /**
     * 各物料出库后在库可用量（物料编号 → 可用量），用于回滚断言
     */
    private List<StockSnapshot> availableAfter;

    /**
     * 本次全局事务是否已提交（true = TC 已收到提交；false 只可能出现在被捕获的失败分支）
     */
    private Boolean globalCommit;

    /**
     * 单行库存快照
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StockSnapshot {

        /**
         * 物料编号
         */
        private Long materialId;

        /**
         * 本次出库数量（正数）
         */
        private BigDecimal quantity;

        /**
         * 出库后在库可用量
         */
        private BigDecimal availableQty;

    }

}
