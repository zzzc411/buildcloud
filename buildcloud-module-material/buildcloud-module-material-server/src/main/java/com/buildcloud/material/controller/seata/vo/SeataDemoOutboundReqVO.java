package com.buildcloud.material.controller.seata.vo;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Seata 跨服务事务演示请求 VO
 *
 * 字段与 {@code SeataOutboundService#outboundAndAccumulateCost} 的入参一一对应，
 * 只是把「明细」与「单价」用 Map 承载（物料编号 → 数量 / 单价），便于用 curl 直接构造演示请求。
 *
 * @author buildcloud
 */
@Data
public class SeataDemoOutboundReqVO {

    /**
     * 申领单编号（同时作为成本归集的 bizNo 后缀，便于两边日志对照同一笔业务）
     */
    @NotNull(message = "申领单编号不能为空")
    private Long requisitionId;

    /**
     * 项目编号（成本归集的目标项目）
     */
    @NotNull(message = "项目编号不能为空")
    private Long projectId;

    /**
     * 出库/退料明细：物料编号 → 数量（正数）
     *
     * 演示时通常只给一行（如 {@code {"1": 30}}）。
     */
    @NotEmpty(message = "明细不能为空")
    private Map<Long, BigDecimal> items;

    /**
     * 物料单价：物料编号 → 单价（元）；缺价的物料按 0 计并在 material 日志里 WARN
     *
     * 可为空（用于演示"缺价"分支）；正常演示应给出。
     */
    private Map<Long, BigDecimal> unitPrices;

    /**
     * **失败开关**：true 时 project 侧故意抛 1-100-040-002，用于演示全局回滚
     */
    private Boolean throwWhen;

}
