package com.buildcloud.material.framework.sentinel;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.buildcloud.material.dal.dataobject.requisition.RequisitionDO;
import com.buildcloud.material.enums.ErrorCodeConstants;
import lombok.extern.slf4j.Slf4j;

/**
 * material 服务侧 Sentinel 熔断降级的 fallback 实现（plan-sp-resilience Phase 2）
 *
 * ========== 为什么 fallback 是**静态方法**而不是实例方法 ==========
 *
 * {@code @SentinelResource(fallback = "...", fallbackClass = MaterialBlockHandler.class)}
 * 的 fallback 类**必须是无状态静态方法**（Sentinel 通过反射调用，不持有 bean 实例）。
 * 这是 sentinel-annotation-aspectj 的固定约定（{@code AbstractSentinelAspectSupport}
 * 按"fallbackClass 的静态方法"解析，实例方法会解析失败）。
 *
 * ========== 签名契约（**单测锁死，见 MaterialBlockHandlerTest**） ==========
 *
 * fallback 方法签名 = 被保护方法参数（**顺序、类型完全一致**）+ 末尾多一个
 * {@code Throwable}（或 {@code BlockException}）；返回类型必须与被保护方法一致
 * （或可赋值）。签名对不上时 sentinel-annotation-aspectj 在**运行期**才解析失败——
 * 表现为「熔断触发时切面直接抛异常」，编译期毫无征兆。所以单测除了直接调用，
 * 还用反射对照被保护方法的参数表逐位核对。
 *
 * ========== fallback 里禁止 DB/Redis 操作（Phase 2 验收标准④） ==========
 *
 * 触发熔断说明下游（Redis/DB）已经系统性劣化，此时 fallback 再去碰下游等于
 * **二次故障**：把熔断器的保护语义直接打穿。本类只做两件事：记一条 warn 日志、
 * 返回业务可理解的结果（不抛异常——抛异常会被基座全局异常处理器转成 500，
 * 用户看到的就不是"服务繁忙"而是系统错误）。
 *
 * ========== 与 HotspotRateLimiter 的顺序关系（ADR-008 §决策 7） ==========
 *
 * 请求判定顺序固定为：**网关限流 → 基座 @RateLimiter → 自研热点限流
 * （HotspotRateLimiter，按 materialId，在 submitRequisition 内部执行）→ 熔断
 * （本类承接 fallback）→ 业务**。限流在先（主动拒绝超量，成本最低），熔断在后
 * （保护下游不被打穿，代价是丢弃能正常服务的请求）。熔断打开时请求在进入
 * submitRequisition 方法体**之前**就被 fallback 短路，根本到不了
 * HotspotRateLimiter——两层互不替代：限流管"正常系统下的单物料过载"，
 * 熔断管"系统已劣化后的整体止损"。
 *
 * @author buildcloud
 */
@Slf4j
public final class MaterialBlockHandler {

    private MaterialBlockHandler() {
        // 工具类，静态方法集合，禁止实例化（fallbackClass 要求静态方法，不需要实例）
    }

    // ========== 资源 1：预扣入口（stock-prededuct） ==========

    /**
     * 预扣入口的 fallback（保护对象：{@code RequisitionServiceImpl#submitRequisition}）
     *
     * <p>签名契约 = {@code submitRequisition(Long id)} 的参数 + 末尾 {@code BlockException}。
     * 返回类型必须是 {@code RequisitionDO}（与被保护方法一致，Sentinel 反射调用时校验）。
     *
     * <p>返回 {@code null} 而不是伪造一个 RequisitionDO：单据号、状态、审批状态全空的假 DO
     * 会被调用方误当成真实业务对象（{@code RequisitionController#submitRequisition} 会把它
     * 转 RespVO 返回给前端），比 null 危险得多。Controller 层对 null 的处理：
     * {@code @SentinelResource} 切面在 fallback 返回后直接作为方法返回值传递，
     * 而 {@code RequisitionController#submitRequisition} 会对 null 显式转
     * {@link ErrorCodeConstants#STOCK_PREDEDUCT_DEGRADE} 的 {@code CommonResult}（见该类注释）。
     *
     * <p>用 {@code BlockException}（不是 {@code Throwable}）：本入口走的是
     * {@code fallbackClass} + {@code blockHandlerClass} 双注册中的 **blockHandler 语义**——
     * 我们要兜的是"熔断触发"这一个确定事件，业务异常（库存不足等）有自己的业务错误码，
     * 不该被 fallback 吞掉改语义。blockHandler 签名末尾必须是 {@code BlockException}。
     *
     * @param id 申领单编号（与被保护方法参数一致）
     * @param ex 熔断触发异常（DegradeBlockException）
     * @return {@code null}（Controller 层转友好提示）
     */
    public static RequisitionDO submitRequisitionBlockHandler(Long id, BlockException ex) {
        // 只记日志 + 返回 null：不查任何下游（熔断期间 Redis/DB 都可能是故障源）
        log.warn("[submitRequisitionBlockHandler][预扣入口触发熔断降级 requisitionId={} rule={} limitApp={}]",
                id, ex.getRule() == null ? "unknown" : ex.getRule().getClass().getSimpleName(),
                ex.getRuleLimitApp());
        return null;
    }

    // ========== 资源 2：库存查询入口（stock-query） ==========

    /**
     * 库存查询入口的 fallback（保护对象：{@code StockController#getStock}）
     *
     * <p>签名契约 = {@code getStock(Long id)} 的参数 + 末尾 {@code BlockException}。
     *
     * <p>为什么 {@code @SentinelResource} 加在 **Controller** 的 getStock 上而不是
     * {@code StockServiceImpl#getStock}：Service 方法返回 {@code MaterialStockDO}，
     * fallback 想返回"业务可理解的 CommonResult"就必须让 fallback 返回类型与原方法一致——
     * 只有 Controller 方法本身返回 {@code CommonResult<StockRespVO>}，fallback 才能返回
     * {@code CommonResult.error(STOCK_QUERY_DEGRADE)} 而不破坏类型契约。这也符合
     * plan-sp-resilience Phase 2 任务原文「fallback 返回业务可理解的 CommonResult（不抛 500）」。
     *
     * @param id 库存编号（与被保护方法参数一致）
     * @param ex 熔断触发异常
     * @return 业务可理解的失败响应（code=1-102-130-001「库存查询服务繁忙」）
     */
    public static CommonResult<Object> stockQueryBlockHandler(Long id, BlockException ex) {
        log.warn("[stockQueryBlockHandler][库存查询触发熔断降级 stockId={} rule={} limitApp={}]",
                id, ex.getRule() == null ? "unknown" : ex.getRule().getClass().getSimpleName(),
                ex.getRuleLimitApp());
        // CommonResult<Object> 可赋值给 CommonResult<StockRespVO> 的调用语境
        // （Sentinel 反射调用按原方法返回类型承载，泛型擦除后兼容）
        return CommonResult.error(ErrorCodeConstants.STOCK_QUERY_DEGRADE);
    }
}
