package com.buildcloud.project.api.report.dto;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 收付款明细行 DTO（报表中心「收付款汇总」口径，plan-w6 Phase 3）
 *
 * ========== 它与 {@link ProjectCostReportRowDTO} 的口径差异（很容易混，这里钉死） ==========
 *
 * | 报表 | 事实来源 | 一行代表 | 金额方向 |
 * | --- | --- | --- | --- |
 * | 项目成本 | {@code bc_project_cost}（归集表） | 项目 × 成本类型 的**累计值** | 正数=成本增加 |
 * | 收付款 | {@code bc_contract_payment_record}（流水表） | 一张收付款单（**逐笔**） | 1-收款 / 2-付款 |
 *
 * 为什么收付款取逐笔流水而不是合同表上那个 {@code paid_amount} 累计列：
 * 1. 收付款汇总天然要按「收款/付款」两侧分列，也要按时间区间取；
 *    累计列只有一个净值，拆不出方向，也切不了区间（历史任意区间的收付无法回算）；
 * 2. 逐笔流水是**审计口径**（财务对账只认流水），累计列是派生值，
 *    报表若读派生值，一旦累计列被某次漏更新污染，报表会跟着一起错且无法发现。
 *
 * 项目维度：{@code bc_contract_payment_record} 自己没有 project_id，只能经 {@code bc_contract} 关联取。
 * 本 DTO 的 {@link #projectId} 就是关联后的结果（project 侧一次 join 出，避免报表侧再调一次合同接口、
 * 也避免报表侧缓存一份项目-合同映射导致不一致）。
 *
 * @author buildcloud
 */
@Data
public class PaymentReportRowDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 收付款流水编号（bc_contract_payment_record.id）
     */
    private Long id;

    /**
     * 所属合同编号（bc_contract.id）
     */
    private Long contractId;

    /**
     * 关联项目编号（经 bc_contract.project_id 关联；合同未挂项目时为 null）
     */
    private Long projectId;

    /**
     * 类型：1-收款 2-付款
     *
     * 见 {@link com.buildcloud.contract.enums.contract.PaymentRecordTypeEnum}
     */
    private Integer type;

    /**
     * 金额（元，正数，方向由 {@link #type} 表达）
     */
    private BigDecimal amount;

    /**
     * 关联审批单号（人工登记时为 null）
     */
    private String approvalNo;

    /**
     * 实际收付款日期
     */
    private java.time.LocalDate payDate;

    /**
     * 创建时间
     */
    private java.time.LocalDateTime createTime;

}
