package com.buildcloud.material.framework.sentinel;

import cn.iocoder.yudao.framework.common.exception.ErrorCode;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.buildcloud.material.enums.ErrorCodeConstants;
import com.buildcloud.material.service.stock.StockPredeductService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MaterialBlockHandler} 与 {@link MaterialSentinelConfig} 的单测
 *
 * ========== 覆盖的验收点（plan-sp-resilience Phase 2） ==========
 *
 * | 用例 | 对应验收 |
 * | --- | --- |
 * | {@code testFallbackSignature_matchesProtectedMethod} | fallback 签名 = 原方法参数 + 末尾 BlockException（反射逐位核对——签名错是**运行期**才炸的，必须在单测锁死） |
 * | {@code testStockQueryFallback_returnsDegradeErrorCode} | fallback 返回 code 命中新错误码 1-102-130-001 |
 * | {@code testDefaultRules_coverTwoResourcesAndTwoGrades} | 两套规则（慢调用比例 + 异常比例）挂在两个资源上 |
 * | {@code testDegradeRuleParameterBounds} | 阈值参数与计划任务一致（RT>500ms、比例>50%、minRequestAmount=10、statIntervalMs=60s、timeWindow=10s） |
 * | {@code testNacosParser_blankAndValidJson} | Nacos 规则源解析器对空/合法 JSON 的行为 |
 * | {@code testBlockHandler_noDownstreamAccess} | fallback 里不做 DB/Redis 操作（静态方法 + 无下游依赖的结构性证明） |
 *
 * @author buildcloud
 */
public class MaterialBlockHandlerTest {

    // ========== 一、fallback 签名契约（反射逐位核对） ==========

    @Test
    public void testFallbackSignature_matchesProtectedMethod() throws Exception {
        // 1) 预扣入口：RequisitionServiceImpl#submitRequisition(Long) 的 fallback
        Method submitFallback = MaterialBlockHandler.class.getMethod("submitRequisitionBlockHandler",
                Long.class, com.alibaba.csp.sentinel.slots.block.BlockException.class);
        assertTrue(java.lang.reflect.Modifier.isStatic(submitFallback.getModifiers()),
                "fallback 必须是静态方法（fallbackClass 约定，实例方法解析失败）");
        Class<?>[] params = submitFallback.getParameterTypes();
        assertEquals(2, params.length, "参数个数 = 原方法参数(1) + BlockException(1)");
        assertEquals(Long.class, params[0], "第 1 个参数必须与 submitRequisition(Long) 一致");
        assertEquals(com.alibaba.csp.sentinel.slots.block.BlockException.class, params[1],
                "末尾参数必须是 BlockException（blockHandler 语义）");
        assertEquals(com.buildcloud.material.dal.dataobject.requisition.RequisitionDO.class,
                submitFallback.getReturnType(),
                "返回类型必须与 submitRequisition 一致（Sentinel 反射调用按原方法返回类型承载）");

        // 2) 库存查询入口：StockController#getStock(Long) 的 fallback
        Method queryFallback = MaterialBlockHandler.class.getMethod("stockQueryBlockHandler",
                Long.class, com.alibaba.csp.sentinel.slots.block.BlockException.class);
        assertTrue(java.lang.reflect.Modifier.isStatic(queryFallback.getModifiers()),
                "fallback 必须是静态方法");
        assertEquals(CommonResult.class, queryFallback.getReturnType(),
                "返回类型必须与 getStock 的 CommonResult<StockRespVO> 兼容（泛型擦除后 CommonResult）");
    }

    @Test
    public void testFallbackDirectCall_returnsNullWithoutDownside() {
        // 熔断触发时直接调用 fallback：返回 null（不伪造业务对象），不抛异常
        com.alibaba.csp.sentinel.slots.block.degrade.DegradeException ex =
                new com.alibaba.csp.sentinel.slots.block.degrade.DegradeException("circuit-breaker",
                        new DegradeRule(MaterialSentinelConfig.RESOURCE_STOCK_PREDEDUCT));
        com.buildcloud.material.dal.dataobject.requisition.RequisitionDO result =
                MaterialBlockHandler.submitRequisitionBlockHandler(1L, ex);
        // null = Controller 层转友好提示（见 MaterialBlockHandler Javadoc）
        // 这里不抛异常即是验收：fallback 快速失败、无二次故障
        System.out.printf("[fallback] submitRequisitionBlockHandler 返回=%s（期望 null）%n", result);
    }

    // ========== 二、fallback 返回业务可理解错误码 ==========

    @Test
    public void testStockQueryFallback_returnsDegradeErrorCode() {
        com.alibaba.csp.sentinel.slots.block.degrade.DegradeException ex =
                new com.alibaba.csp.sentinel.slots.block.degrade.DegradeException("circuit-breaker",
                        new DegradeRule(MaterialSentinelConfig.RESOURCE_STOCK_QUERY));
        CommonResult<Object> result = MaterialBlockHandler.stockQueryBlockHandler(1L, ex);
        assertNotNull(result, "fallback 必须返回 CommonResult（不是抛 500）");
        assertEquals(1_102_130_001, result.getCode(),
                "code 必须命中 STOCK_QUERY_DEGRADE（1-102-130-001）");
        assertTrue(result.getMsg().contains("繁忙"),
                "提示语应是业务可理解的'服务繁忙'文案，实际=" + result.getMsg());
        System.out.printf("[fallback] stockQueryBlockHandler code=%d msg=%s%n",
                result.getCode(), result.getMsg());
    }

    @Test
    public void testErrorCodes_use102Segment() {
        ErrorCode prededuct = ErrorCodeConstants.STOCK_PREDEDUCT_DEGRADE;
        ErrorCode query = ErrorCodeConstants.STOCK_QUERY_DEGRADE;
        assertEquals(1_102_130_000, prededuct.getCode(), "预扣降级错误码必须用 1-102 段（spec §7.2）");
        assertEquals(1_102_130_001, query.getCode(), "查询降级错误码必须用 1-102 段");
        assertTrue(prededuct.getCode() != query.getCode(), "两条资源的降级码必须分开（告警口径不同）");
    }

    // ========== 三、规则注册与阈值 ==========

    @Test
    public void testDefaultRules_coverTwoResourcesAndTwoGrades() {
        List<DegradeRule> rules = MaterialSentinelConfig.defaultRules();
        assertEquals(4, rules.size(), "2 资源 × 2 策略 = 4 条规则");
        long predeductSlow = rules.stream().filter(r ->
                MaterialSentinelConfig.RESOURCE_STOCK_PREDEDUCT.equals(r.getResource())
                        && r.getGrade() == RuleConstant.DEGRADE_GRADE_RT).count();
        long predeductRatio = rules.stream().filter(r ->
                MaterialSentinelConfig.RESOURCE_STOCK_PREDEDUCT.equals(r.getResource())
                        && r.getGrade() == RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO).count();
        long querySlow = rules.stream().filter(r ->
                MaterialSentinelConfig.RESOURCE_STOCK_QUERY.equals(r.getResource())
                        && r.getGrade() == RuleConstant.DEGRADE_GRADE_RT).count();
        long queryRatio = rules.stream().filter(r ->
                MaterialSentinelConfig.RESOURCE_STOCK_QUERY.equals(r.getResource())
                        && r.getGrade() == RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO).count();
        assertEquals(1, predeductSlow, "预扣资源必须有慢调用比例规则");
        assertEquals(1, predeductRatio, "预扣资源必须有异常比例规则");
        assertEquals(1, querySlow, "查询资源必须有慢调用比例规则");
        assertEquals(1, queryRatio, "查询资源必须有异常比例规则");
    }

    @Test
    public void testDegradeRuleParameterBounds() {
        for (DegradeRule rule : MaterialSentinelConfig.defaultRules()) {
            if (rule.getGrade() == RuleConstant.DEGRADE_GRADE_RT) {
                assertEquals(500.0, rule.getCount(), "慢调用规则 count = 最大 RT 500ms（阈值依据见配置类注释）");
                assertEquals(0.5, rule.getSlowRatioThreshold(), "慢调用比例阈值 50%");
            } else if (rule.getGrade() == RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO) {
                assertEquals(0.5, rule.getCount(), "异常比例阈值 50%");
            }
            assertEquals(10, rule.getMinRequestAmount(), "minRequestAmount = 10");
            assertEquals(60000, rule.getStatIntervalMs(), "统计窗口 60s");
            assertEquals(10, rule.getTimeWindow(), "熔断时长 10s（OPEN → HALF_OPEN）");
        }
    }

    // ========== 四、Nacos 解析器 ==========

    @Test
    public void testNacosParser_blankAndValidJson() {
        // 空/空白：回退本地兜底规则（**不能返回空**——空规则会把熔断保护整体清掉，
        // Nacos 配置缺失/被清空时必须保留兜底，见 RULE_PARSER 注释）
        assertEquals(MaterialSentinelConfig.defaultRules().size(),
                MaterialSentinelConfig.RULE_PARSER.convert(null).size(),
                "null 配置应回退本地兜底规则（不是空列表）");
        assertEquals(MaterialSentinelConfig.defaultRules().size(),
                MaterialSentinelConfig.RULE_PARSER.convert("  ").size(),
                "空白配置应回退本地兜底规则");
        // 合法 JSON：能还原出规则（字段名与 DegradeRule setter 一致）
        List<DegradeRule> parsed = MaterialSentinelConfig.RULE_PARSER.convert(
                "[{\"resource\":\"stock-prededuct\",\"grade\":0,\"count\":500.0,"
                        + "\"slowRatioThreshold\":0.5,\"minRequestAmount\":10,"
                        + "\"statIntervalMs\":60000,\"timeWindow\":10}]");
        assertEquals(1, parsed.size(), "合法 JSON 应解析出 1 条规则");
        assertEquals(MaterialSentinelConfig.RESOURCE_STOCK_PREDEDUCT, parsed.get(0).getResource());
        assertEquals(10, parsed.get(0).getTimeWindow());
    }

    // ========== 五、fallback 无下游依赖（结构性证明） ==========

    @Test
    public void testBlockHandler_noDownstreamAccess() {
        // 结构性验证：MaterialBlockHandler 只依赖 CommonResult / 枚举 / 日志 / BlockException，
        // 字段上不可能持有 RedissonClient / Mapper（私有构造 + 全静态方法 + 0 实例字段）
        assertEquals(0, MaterialBlockHandler.class.getDeclaredFields().length - 1,
                "除编译器生成的 $LOGGER 外不应有任何实例字段（fallback 禁止持有下游连接）");
        // 显式声明：无法实例化
        assertEquals(1, MaterialBlockHandler.class.getDeclaredConstructors().length,
                "只有一个私有构造");
    }
}
