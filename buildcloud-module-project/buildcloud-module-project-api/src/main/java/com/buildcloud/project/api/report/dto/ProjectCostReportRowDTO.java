package com.buildcloud.project.api.report.dto;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 项目成本明细行 DTO（报表中心「项目成本」口径的唯一来源，plan-w6 Phase 3）
 *
 * ========== 为什么这行数据必须由 project 服务「算好」再交给报表中心 ==========
 *
 * 报表域的三类汇总（项目成本 / 材料消耗 / 收付款）明细分散在 project 与 material 两个服务的库里。
 * 报表中心**不直连别人的库**（AGENTS R-2 精神：跨服务只走 RPC，不共享表），所以明细只能由
 * 数据归属方提供。本 DTO 就是 project 侧对「成本归集行」的对简报文：
 *
 * <pre>
 *   bc_project_cost 一行  →  本 DTO 一行（项目 × 成本类型 一行）
 * </pre>
 *
 * 取 `bc_project_cost` 而不是 material 侧的 `bc_stock_log` 做成本明细，理由是**口径只该有一个**：
 * 成本归集表就是本系统对「项目成本」的定义（见 sql/buildcloud/12-project-cost.sql 第 1 节），
 * 报表若改用流水自算 SUM，会立刻出现「归集表 100、报表算 99.99」的二次一致性问题——
 * 而这正是 W6 Phase 3 要避免的东西。
 *
 * ========== 为什么带 {@link #updateTime} ==========
 *
 * 更新时间是**累加发生的时间**：归集表只保留累计值（一行多次累加），不保留每笔明细。
 * 它让报表侧能回答「这段时间成本有没有动过」，也是导出时按时间区间过滤的唯一可用维度。
 * 需要逐笔追溯时看 material 侧流水（出库单号 bizNo 可串起来），不需要在归集表里再存一份。
 *
 * ========== 为什么实现 Serializable ==========
 *
 * Feign 走 HTTP+JSON，本不需要；但 RPC 契约的 DTO 实现 Serializable 是基座口径
 * （对照 {@code BpmProcessInstanceApi} 的 DTO），且将来若换 Dubbo 传输不需要改契约。
 *
 * @author buildcloud
 */
@Data
public class ProjectCostReportRowDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 成本归集编号（bc_project_cost.id）
     */
    private Long id;

    /**
     * 项目编号（bc_project.id）
     */
    private Long projectId;

    /**
     * 成本类型：1-材料成本 2-人工 3-机械 4-分包 5-其他
     *
     * 见 {@link com.buildcloud.project.enums.project.ProjectCostTypeEnum}
     */
    private Integer costType;

    /**
     * 累计金额（元）
     *
     * 精度 decimal(18,2)，与归集表同口径；**负数表示冲回**（退料冲正）。
     */
    private BigDecimal amount;

    /**
     * 该行最后被累加的时间（bc_project_cost.update_time）
     */
    private LocalDateTime updateTime;

}
