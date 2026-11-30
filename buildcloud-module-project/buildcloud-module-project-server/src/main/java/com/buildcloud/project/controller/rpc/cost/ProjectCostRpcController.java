package com.buildcloud.project.controller.rpc.cost;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.framework.tenant.core.util.TenantUtils;
import com.buildcloud.project.api.cost.ProjectCostApi;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import com.buildcloud.project.enums.ApiConstants;
import com.buildcloud.project.service.cost.ProjectCostService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 项目成本归集 RPC 接口的实现（**Seata AT 全局事务的参与方入口**）
 *
 * ========== 为什么放在 {@code controller.rpc} 而不是 {@code controller.admin} ==========
 * 基座的包路径约定同时决定了三件事，写错会静默改错语义（见 {@code YudaoWebAutoConfiguration}
 * 与 {@code SecurityConfiguration}）：
 *
 * | 包路径 | URL 前缀 | 鉴权 |
 * | --- | --- | --- |
 * | {@code **.controller.admin.**} | {@code /admin-api} | 需要登录 + {@code @PreAuthorize} 权限 |
 * | {@code **.controller.rpc.**} | 不加 admin 前缀 = {@code /rpc-api}（路径自己带） | 内网调用，无管理端鉴权 |
 *
 * 本接口是**服务间调用**（material → project），不该走管理端鉴权：
 * 加 {@code @PreAuthorize} 会让 Feign 调用因为"没有登录用户上下文"而 403；
 * 放到 admin 包下更糟——URL 会变成 {@code /admin-api/rpc-api/...}，与 Feign 声明的路径对不上。
 *
 * ========== 与 {@link ProjectCostApi} 的路径契约 ==========
 * 两边都用 {@link ApiConstants#PREFIX} 拼串：
 * {@code /rpc-api} + {@code /buildcloud-project} + {@code /cost/accumulate}
 * = {@code /rpc-api/buildcloud-project/cost/accumulate}。
 * 共享常量而不是两处各写一版字符串，是 W4 教训（L2-12：三处路径必须一致的核对表）的结构化修复。
 *
 * ========== 多租户上下文：为什么这里要显式处理（**集成期实测踩到的真实缺陷**） ==========
 * 基座的多租户是"请求头驱动"的：
 * <pre>
 *   TenantContextWebFilter：读请求头 tenant-id → TenantContextHolder.setTenantId(...)
 *   TenantRequestInterceptor（Feign）：把 TenantContextHolder 的值写进 tenant-id 请求头
 * </pre>
 * 这条链在**用户请求**场景下是闭合的；但在**服务间全局事务**场景下，头一次调用就可能根本没有
 * tenant-id：
 * <ol>
 *   <li>发起方若由定时任务/消息消费触发，{@code TenantContextHolder} 里没有租户；
 *       {@code TenantRequestInterceptor} 见值为 null 就**不加头**（不是加 0）；</li>
 *   <li>本接口收到无头请求 → {@code TenantContextWebFilter} 不设置上下文；</li>
 *   <li>写 {@code bc_project_cost}（DO extends TenantBaseDO，R-8）时，多租户插件取
 *       {@code TenantContextHolder.getRequiredTenantId()} → 抛
 *       {@code NPE: TenantContextHolder 不存在租户编号}，接口 500。</li>
 * </ol>
 *
 * 处置（本 Phase 选定，依据 AGENTS R-4：不擅自改基座多租户定义）：
 * <b>有头则用头的租户；无头视为单租户部署（租户 0 = 基座 {@code TenantUtils.GLOBAL_TENANT_ID}）</b>。
 * 本项目是**单租户信息化系统**（spec 未做 SaaS 多租户），所以"无头 = 租户 0"是本项目的正确语义，
 * 而不是"忽略租户校验"：
 * <ul>
 *   <li>如果上层的 {@code TenantContextHolder} 已有值（例如发起方本身处在某个租户请求里，
 *       头也被 {@code TenantRequestInterceptor} 透传过来了），就用那个值——**不覆盖**；</li>
 *   <li>只有"没有头"时，才补上全局租户 0，让多租户插件能正常拼出 {@code tenant_id = 0} 条件，
 *       与"单租户库"的实际数据（{@code tenant_id} 默认 0）一致。</li>
 * </ul>
 * 这个判断放在 Controller 层而不是 Service 层：它是**协议层**的关心点（请求头缺失的兜底），
 * 放在 Service 会让 Service 的单元测试也必须准备租户上下文。
 *
 * @author buildcloud
 */
@RestController
@Validated
@Slf4j
public class ProjectCostRpcController {

    @Resource
    private ProjectCostService projectCostService;

    /**
     * 累加项目成本归集
     *
     * 事务边界在 Service（{@code @Transactional}）；本类只做协议转换（DTO → Service → CommonResult）。
     * **本方法不要加 try-catch 把异常吞成 success**：全局回滚依赖异常沿调用链抛回发起方，
     * 参与方把失败包装成 200 会让发起方误以为成功、提交全局事务——
     * 结果就是「库存扣了、成本没加」的永久不一致，且没有任何日志提示。
     *
     * @param reqDTO 累加请求
     * @return 累加后的累计金额
     */
    @PostMapping(ApiConstants.PREFIX + "/cost/accumulate")
    public CommonResult<BigDecimal> accumulateCost(@RequestBody ProjectCostAccumulateReqDTO reqDTO) {
        log.info("[accumulateCost][RPC 收到成本累加请求 projectId={} costType={} amount={} bizNo={} tenantId={}]",
                reqDTO == null ? null : reqDTO.getProjectId(),
                reqDTO == null ? null : reqDTO.getCostType(),
                reqDTO == null ? null : reqDTO.getAmount(),
                reqDTO == null ? null : reqDTO.getBizNo(),
                TenantContextHolder.getTenantId());
        // 无租户头时兜底为全局租户（单租户部署语义），已有值则不覆盖（见类注释）
        Long tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            tenantId = TenantUtils.GLOBAL_TENANT_ID;
            log.debug("[accumulateCost][请求无 tenant-id 头，按单租户部署兜底为全局租户 0]");
        }
        return TenantUtils.execute(tenantId, () -> success(projectCostService.accumulateCost(reqDTO)));
    }

}
