package com.buildcloud.material.api.report.dto;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 材料消耗明细行 DTO（报表中心「材料消耗汇总」口径，plan-w6 Phase 3）
 *
 * ========== 口径定义：什么算"消耗" ==========
 *
 * 取 {@code bc_stock_log} 中 {@code biz_type = 2}（申领扣减）与 {@code biz_type = 4}（冲正）的流水，
 * 它们的 {@link #quantity} **带符号**（扣减为负、冲正为正），因此
 * 「净消耗量 = -Σquantity」（把负数取反成正数消耗）。
 *
 * 为什么不直接用 {@code bc_requisition_item.quantity} 求和：
 * 1. 申领明细是**意图**（申请多少），流水是**事实**（实际扣了多少）。部分回退、冲正只体现在流水上；
 * 2. 单价与金额口径只有流水侧才有（同一物料不同批次入库价不同），用申领量 × 单价会算错成本，
 *    而这正是"汇总与明细对不上"最常见的根因。
 *
 * ========== 为什么没有金额列 ==========
 *
 * {@code bc_stock_log} 没有金额列（材料域 SLA 里金额属报表域聚合口径，见 07-material.sql 第 1 节）。
 * 材料消耗汇总的主口径是**数量**（按物料/项目），金额口径由项目成本归集（材料成本）给出，
 * 两者在报表里并列展示而不互相推导——推导就会引入"单价从哪来"的隐性假设。
 *
 * ========== 分片键 ==========
 *
 * {@link #projectId} 是 {@code bc_stock_log} 的分片键（spec §6.3，W6 按 project_id 哈希 4 库 8 表）。
 * 本 DTO 不携带分片号：分片由提供方（material，ShardingSphere 路由）与消费方（报表的
 * XXL-Job 分片）各自处理，传输层只出现业务键，避免把存储拓扑泄漏进 RPC 契约。
 *
 * @author buildcloud
 */
@Data
public class MaterialConsumeReportRowDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 流水编号（bc_stock_log.id）
     */
    private Long id;

    /**
     * 所属项目（bc_project.id，同时是分片键）
     */
    private Long projectId;

    /**
     * 物料（bc_material.id）
     */
    private Long materialId;

    /**
     * 业务类型：2-申领扣减 4-冲正（本 DTO 只会出现这两类）
     */
    private Integer bizType;

    /**
     * 业务单号（申领单号 req_no / 入库单号），用于追溯
     */
    private String bizNo;

    /**
     * 变动数量（**带符号**：申领扣减为负、冲正为正）
     */
    private BigDecimal quantity;

    /**
     * 流水创建时间（= 消耗发生时间）
     */
    private LocalDateTime createTime;

}
