package com.buildcloud.project.service.cost;

import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;

import java.math.BigDecimal;

/**
 * 项目成本归集 Service 接口（**Seata AT 全局事务的参与方**，plan-w6 Phase 1）
 *
 * ========== 为什么叫「归集」而不是「成本管理」 ==========
 * 本服务不拥有成本的**来源**（材料消耗来自 material 的出库流水，人工/机械来自合同结算），
 * 它只负责「把别的服务算出来的成本，按项目 + 类型累加起来」。
 * 把职责限定在归集，才能让这张表的写入路径只有一条（原子累加），
 * 从而让「跨服务一致性」这件难事只有一个需要关心的写点。
 *
 * @author buildcloud
 */
public interface ProjectCostService {

    /**
     * 累加项目成本归集
     *
     * 由 {@code ProjectCostRpcController}（/rpc-api/buildcloud-project/cost/accumulate）调用，
     * 处于**发起方（material）的全局事务之内**：本方法所在本地事务一阶段结束时，
     * Seata 会把「成本归集行的前/后镜像」写入本服务数据源的 undo_log；
     * 发起方随后失败时，TC 通知本服务按前镜像补偿。
     *
     * 因此本方法只需要关心**本地**正确性（原子累加 + 幂等），不需要写任何补偿代码——
     * 这正是 AT 模式相对「TCC / 本地消息表」的工程收益（见 docs/architecture/design-seata.md）。
     *
     * @param reqDTO 累加请求（含演示用 throwWhen 开关）
     * @return 累加后的累计金额（元）
     */
    BigDecimal accumulateCost(ProjectCostAccumulateReqDTO reqDTO);

}
