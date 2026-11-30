package com.buildcloud.material.service.seata;

import com.buildcloud.project.api.cost.ProjectCostApi;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import com.buildcloud.project.enums.cost.ProjectCostTypeConstants;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 「出库并回写项目成本」跨服务方法（**Seata AT 全局事务的发起方**，spec v1.2 §6.4 / plan-w6 Phase 1）
 *
 * ========== 场景 ==========
 * 审批通过回调链路：material 出库扣减（本地 DB：库存行 + 流水行）
 * → project 项目成本归集更新（跨服务 RPC：成本累加）。
 * 两者必须**同成同败**：库存扣了而成本没加，项目成本会永久偏低，
 * 而这是财务报表口径的错误，事后只能靠人工对账发现。
 *
 * ========== 为什么这个“跨服务方法”要单独存在，而不直接塞进 RequisitionApprovalServiceImpl#outbound ==========
 * 三点理由：
 * <ol>
 *   <li>**作用域隔离**：{@code outbound} 是 W4-P5 的既有业务动作（状态机 CAS），
 *       它的调用方遍及 Controller、审批回调、超时关单。给它加 {@code @GlobalTransactional}
 *       会让**所有**出库路径（包括不该受 TC 故障影响的路径）都依赖 Seata 可用——
 *       这是把可用性风险放大到全链路。本类只给"需要跨服务一致"的那一个入口加全局事务；</li>
 *   <li>**并行写者隔离**：W6 期间还有 worker 在改 material 的 service/config（如防护组件），
 *       新建类而不是改既有类的写方法，能让两边的 diff 不重叠（L3-17）；</li>
 *   <li>**可测试性**：{@link ProjectCostApi} 可以直接替身注入，无需启动 project 服务即可测
 *       "参与方失败 → 发起方回滚"的语义（见 SeataOutboundServiceTest）。</li>
 * </ol>
 *
 * ========== 与 V1/V2 链路的关系（不要混用） ==========
 * 本类是**第三种**扣库存的写法，与既有两套并存且**互不替代**：
 * <pre>
 * V1 行锁（RequisitionV1SubmitHandler）      ：提交即扣，压测对照组，本地事务
 * V2 Lua 预扣 + 事务消息（RequisitionDeduct*）：高并发主链路，最终一致，跨资源靠对账兜底
 * 本类 Seata AT（SeataOutboundService）      ：跨服务强一致，低频（审批通过后在库出库动作），
 *                                              代价是全局锁（见 design-seata.md）
 * </pre>
 * 既有的 {@code RequisitionApprovalServiceImpl#outbound}（状态 CAS，不碰库存）继续保留：
 * 它是纯本地状态推进，没有跨服务写，不需要全局事务。本方法**不修改它的状态机**，
 * 只做"库存 + 成本"两件事——保持状态机唯一，是避免"出库两次"的前提。
 *
 * @author buildcloud
 */
public interface SeataOutboundService {

    /**
     * 出库并把材料成本回写到项目（**全局事务入口**）
     *
     * 全局事务的成功条件（全部满足才提交）：
     * 1. 每行明细的库存扣减都影响 1 行（{@code available_qty >= quantity}，防超卖最后防线）；
     * 2. 每行明细都写入一条 {@code biz_type=2} 的扣减流水（与库存扣减同一本地事务）；
     * 3. project 服务的成本累加 RPC 返回成功。
     *
     * 任一步失败 → 抛异常 → 本地事务回滚 + 全局事务回滚（project 侧按 undo_log 补偿）。
     *
     * @param requisitionId 申领单编号（同时作为成本归集的 bizNo，便于追源）
     * @param projectId     项目编号
     * @param items         本次出库明细（物料 → 数量，数量必须 > 0）
     * @param unitPrices    物料单价（物料 → 单价，元）；缺价的物料按 0 计算并在日志里告警
     * @param throwWhen     **演示/测试用失败开关**：true 时让 project 侧故意失败，用于验证全局回滚
     * @return 执行结果快照（金额、出库后可用量、是否已提交）
     */
    SeataOutboundResult outboundAndAccumulateCost(Long requisitionId, Long projectId,
                                                  Map<Long, BigDecimal> items,
                                                  Map<Long, BigDecimal> unitPrices,
                                                  boolean throwWhen);

    /**
     * 退料并把材料成本从项目成本中冲回（**全局事务入口**，出库的逆过程）
     *
     * 为什么不只是"调用出库方法传负数"：库存侧对称（回库 = 累加），
     * 但成本侧必须是**负数累加**（{@code amount = amount + (-x)}），
     * 而 {@code ProjectCostAccumulateReqDTO#amount} 的正负语义由调用方决定。
     * 把方向显式写在方法名上，比让调用方传负数量更不容易错
     * （负数数量会穿过 {@code available_qty >= quantity} 的条件更新，把回库写成扣库）。
     *
     * @param requisitionId 申领单编号
     * @param projectId     项目编号
     * @param items         本次退料明细（物料 → 数量，正数）
     * @param unitPrices    物料单价（物料 → 单价，元）
     * @param throwWhen     演示用失败开关（同 {@link #outboundAndAccumulateCost}）
     * @return 执行结果快照（金额为负数，表示成本冲回）
     */
    SeataOutboundResult returnAndReverseCost(Long requisitionId, Long projectId,
                                             Map<Long, BigDecimal> items,
                                             Map<Long, BigDecimal> unitPrices,
                                             boolean throwWhen);

    /**
     * 材料成本类型常量（= {@link ProjectCostTypeConstants#MATERIAL}）
     *
     * 抽出来是为了让 {@code SeataOutboundServiceTest} 不必依赖枚举值本身；
     * 值必须与枚举一致（单测断言）。
     */
    Integer COST_TYPE_MATERIAL = ProjectCostTypeConstants.MATERIAL;

    /**
     * 构造成本累加请求（**测试与演示共用**，保证两条路径的请求形状一致）
     *
     * 放在接口上而不是实现类里：集成测试要直接构造"参与方请求"来驱动 project 侧，
     * 若请求形状在实现类里私有拼装，测试就得复制一份拼装逻辑——那是测试与实现双份维护的开始。
     *
     * @param projectId 项目编号
     * @param amount    增量金额（正数累加、负数冲回）
     * @param bizNo     业务单号
     * @param throwWhen 失败开关
     * @return 累加请求
     */
    static ProjectCostAccumulateReqDTO buildCostRequest(Long projectId, BigDecimal amount,
                                                        String bizNo, boolean throwWhen) {
        ProjectCostAccumulateReqDTO reqDTO = new ProjectCostAccumulateReqDTO();
        reqDTO.setProjectId(projectId);
        reqDTO.setCostType(COST_TYPE_MATERIAL);
        reqDTO.setAmount(amount);
        reqDTO.setBizNo(bizNo);
        reqDTO.setThrowWhen(throwWhen);
        return reqDTO;
    }

}
