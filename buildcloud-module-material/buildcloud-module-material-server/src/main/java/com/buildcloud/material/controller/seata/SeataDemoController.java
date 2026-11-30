package com.buildcloud.material.controller.seata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.framework.tenant.core.util.TenantUtils;
import com.buildcloud.material.controller.seata.vo.SeataDemoOutboundReqVO;
import com.buildcloud.material.service.seata.SeataOutboundResult;
import com.buildcloud.material.service.seata.SeataOutboundService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;
import static com.buildcloud.material.enums.ErrorCodeConstants.SEATA_DEMO_DISABLED;

/**
 * **Seata 跨服务事务演示接口**（审批通过 → 出库扣减 + 项目成本归集；默认关闭）
 *
 * ========== 它为什么存在 ==========
 * spec §6.4 要求"演示 undo_log 与回滚"。真实触发链（BPM 审批通过 → 回调 → 出库）需要完整的
 * 流程实例 + 登录用户 + 权限上下文，**联调时无法用一条命令复现**；本接口把「出库 + 成本归集」
 * 这段全局事务入口原样暴露出来，让「正常提交 / 故意失败回滚」都能用一条 curl 复现并截图留档。
 *
 * ========== 为什么放在 {@code controller.seata} 而不是 {@code controller.admin}（评审关注点） ==========
 * 基座的包路径约定同时决定 URL 前缀与鉴权（见 {@code YudaoWebAutoConfiguration#configurePathPrefix}）：
 * <pre>
 *   **.controller.admin.**  → /admin-api/...  需要登录 + @PreAuthorize
 *   **.controller.rpc.**    → /rpc-api/...    内网调用
 *   其它包（本类）           → 不加前缀，路径自己写全
 * </pre>
 * 演示接口**不是给终端用户用的**，因此：
 * <ol>
 *   <li>不挂 {@code @PreAuthorize}——本地联调没有登录态（实测：放 admin 包下会被 401 拦掉）；</li>
 *   <li>路径**刻意不叫 {@code /rpc-api/buildcloud-material/**}**：那个前缀在
 *       {@code SecurityConfiguration} 里是 {@code permitAll}（内网 RPC 白名单），
 *       如果演示接口混进去，将来若有人把它开到网关就会变成**无鉴权入口**。
 *       本类用自己的首段 {@code /seata-demo/buildcloud-material/...}，**不在任何白名单里约等于不可达**，
 *       需要在本地 Security 里**显式**放行才可用（见下方说明）；</li>
 *   <li>再叠加 {@code buildcloud.material.seata-demo.enabled} 开关（默认 false）：
 *       两道闸，任一道没开都不可用（fail-closed）。</li>
 * </ol>
 *
 * ========== 本地如何放行（这一步刻意留给开发者手动做） ==========
 * 在 {@code SecurityConfiguration} 的白名单里加：
 * <pre>
 *   registry.requestMatchers("/seata-demo/buildcloud-material/**").permitAll();
 * </pre>
 * 不在 {@code local} profile 自动打开，是为了让"打开演示"这件事**必须留痕在代码/配置里**，
 * 而不是某天被环境变量悄悄开在生产上。
 *
 * @author buildcloud
 */
@Tag(name = "Seata 跨服务事务演示（本地专用，默认关闭）")
@RestController
@RequestMapping(SeataDemoController.PATH_PREFIX)
@Validated
@Slf4j
public class SeataDemoController {

    /**
     * 演示接口路径前缀（**刻意避开 {@code /rpc-api} 与 {@code /admin-api}**，见类注释第 2 点）
     */
    public static final String PATH_PREFIX = "/seata-demo/buildcloud-material";

    @Resource
    private SeataOutboundService seataOutboundService;

    /**
     * 演示开关（默认 false；打开方式见类注释）
     *
     * 用 {@code @Value} 而不是 {@code @ConfigurationProperties}：只有一个布尔值，
     * 而且它需要在**每次请求**时求值（配置中心改完不重启就生效），不值得单建一个类。
     */
    @Value("${buildcloud.material.seata-demo.enabled:false}")
    private boolean demoEnabled;

    /**
     * 演示：出库并回写项目成本（**全局事务**）
     *
     * 请求示例：
     * <pre>
     * POST /seata-demo/buildcloud-material/outbound
     * {"requisitionId":92001,"projectId":9920001,"items":{"1":30},"unitPrices":{"1":2.5},"throwWhen":false}
     * </pre>
     * 把 {@code throwWhen} 改成 {@code true} 即失败路径（project 侧故意抛异常），
     * material 侧库存与流水会一起回滚。
     *
     * @param reqVO 演示请求
     * @return 执行结果（金额 / 出库后可用量 / 是否提交）
     */
    @PostMapping("/outbound")
    @Operation(summary = "演示：出库并回写项目成本（Seata 全局事务）")
    public CommonResult<SeataOutboundResult> outbound(@RequestBody @Valid SeataDemoOutboundReqVO reqVO) {
        assertDemoEnabled();
        return execute(() -> {
            Map<Long, BigDecimal> items = reqVO.getItems();
            return seataOutboundService.outboundAndAccumulateCost(reqVO.getRequisitionId(), reqVO.getProjectId(),
                    items, reqVO.getUnitPrices(), Boolean.TRUE.equals(reqVO.getThrowWhen()));
        }, reqVO);
    }

    /**
     * 演示：退料并冲回项目成本（**全局事务**，出库的逆过程）
     *
     * @param reqVO 演示请求
     * @return 执行结果（金额为负数）
     */
    @PostMapping("/return")
    @Operation(summary = "演示：退料并冲回项目成本（Seata 全局事务）")
    public CommonResult<SeataOutboundResult> returnMaterials(@RequestBody @Valid SeataDemoOutboundReqVO reqVO) {
        assertDemoEnabled();
        return execute(() -> {
            Map<Long, BigDecimal> items = reqVO.getItems();
            return seataOutboundService.returnAndReverseCost(reqVO.getRequisitionId(), reqVO.getProjectId(),
                    items, reqVO.getUnitPrices(), Boolean.TRUE.equals(reqVO.getThrowWhen()));
        }, reqVO);
    }

    /**
     * 在正确的租户上下文里执行（演示接口不是用户请求，没有 tenant-id 头）
     *
     * 与 {@code ProjectCostRpcController} 同一口径：无租户头 → 单租户语义 → 全局租户 0。
     *
     * @param action 动作
     * @param reqVO  请求（仅用于日志）
     * @return 结果
     */
    private CommonResult<SeataOutboundResult> execute(java.util.function.Supplier<SeataOutboundResult> action,
                                                      SeataDemoOutboundReqVO reqVO) {
        Long tenantId = TenantContextHolder.getTenantId();
        Long effectiveTenantId = tenantId == null ? TenantUtils.GLOBAL_TENANT_ID : tenantId;
        log.info("[execute][Seata 演示：requisitionId={} projectId={} throwWhen={} tenantId={}]",
                reqVO.getRequisitionId(), reqVO.getProjectId(), reqVO.getThrowWhen(), effectiveTenantId);
        return TenantUtils.execute(effectiveTenantId, () -> success(action.get()));
    }

    /**
     * 演示开关校验（fail-closed：不配 = 关闭）
     */
    private void assertDemoEnabled() {
        if (!demoEnabled) {
            throw exception(SEATA_DEMO_DISABLED);
        }
    }

}
