package com.buildcloud.project.api.cost;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import com.buildcloud.project.enums.ApiConstants;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.math.BigDecimal;

/**
 * 项目成本归集 RPC 接口（**Seata AT 跨服务场景的被调用方**，plan-w6 Phase 1）
 *
 * ========== 这条链路在整个分布式事务里的角色 ==========
 *
 * 审批通过回调 → material 出库（扣库存 + 写扣减流水）→ **本接口**（项目成本累加）。
 * 前者是全局事务的**发起方**（{@code @GlobalTransactional}），本接口的实现方是**参与方**（RM）：
 * 
 * <pre>
 *   buildcloud-material-server            TC(Seata 8091)          buildcloud-project-server
 *   ── @GlobalTransactional ──────────────► begin ── XID
 *      ① 本地事务：扣库存 + 写流水
 *         + undo_log(branch A) ───────────► register branch A
 *      ② Feign POST + 请求头 TX_XID ───────────────────────────► 参与方拦截器绑定 XID
 *         本接口：本地事务：成本累加
 *                + undo_log(branch B) ─────► register branch B
 *      ③ 全部成功 → commit ──────────────► 二阶段：异步删 undo_log
 *         任一步抛异常 → rollback ────────► 二阶段：按 undo_log 前镜像反向补偿
 * </pre>
 *
 * 两条路由与安全约定（与基座 {@code BpmProcessInstanceApi}、{@code NotifyMessageSendApi} 同构）：
 * 1. {@code @FeignClient(name = ApiConstants.NAME)} → 走 Nacos 服务发现；
 *    服务名必须等于 project-server 的 {@code spring.application.name}，否则 503（L2-12 同款断链）；
 * 2. 路径 {@link ApiConstants#PREFIX} + {@code "/cost/accumulate"}
 *    = {@code /rpc-api/buildcloud-project/cost/accumulate}（R-9 同源：首段 = 服务标识，
 *    与 {@code /admin-api} 的 {@code /buildcloud-project/project} 分开，RPC 走 {@code /rpc-api}）；
 *    实现方 {@code ProjectCostRpcController} 用**同一个常量**拼接路径，
 *    所以两处不会写歪（W4 的三处路径对齐靠人工核对表，这里靠共享常量——更不容易出错）。
 *
 * @author buildcloud
 */
@FeignClient(name = ApiConstants.NAME)
public interface ProjectCostApi {

    /**
     * 累加项目成本归集（幂等语义在调用方，见实现类注释）
     *
     * @param reqDTO 累加请求（项目 / 成本类型 / 金额 / 业务单号 / **演示用失败开关**）
     * @return 统一响应（{@code CommonResult<BigDecimal>}，data = 累加后的累计金额）
     *         —— 必须是 {@link CommonResult}，与基座 {@code BpmProcessInstanceApi} 同口径；
     *         直接返回 {@code BigDecimal} 会让 Feign 反序列化拿不到 code/msg，
     *         调用方就无法区分「成功」与「HTTP 200 + code != 0」的失败（lessons L3-10 的同款陷阱）。
     */
    @PostMapping(ApiConstants.PREFIX + "/cost/accumulate")
    CommonResult<BigDecimal> accumulateCost(@RequestBody ProjectCostAccumulateReqDTO reqDTO);

}
