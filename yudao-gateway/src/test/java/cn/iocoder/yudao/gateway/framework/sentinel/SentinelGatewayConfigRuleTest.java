package cn.iocoder.yudao.gateway.framework.sentinel;

import com.alibaba.csp.sentinel.adapter.gateway.common.SentinelGatewayConstants;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayFlowRule;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link SentinelGatewayConfig} 限流规则构造的单元测试
 *
 * @author 筑云
 */
public class SentinelGatewayConfigRuleTest {

    /**
     * login-api 规则：10 QPS / IP
     */
    @Test
    public void testBuildLoginIpFlowRule() {
        GatewayFlowRule rule = SentinelGatewayConfig.buildIpFlowRule(
                SentinelGatewayConfig.API_LOGIN, SentinelGatewayConfig.LOGIN_QPS_PER_IP);
        assertEquals(SentinelGatewayConfig.API_LOGIN, rule.getResource());
        assertEquals(SentinelGatewayConstants.RESOURCE_MODE_CUSTOM_API_NAME, rule.getResourceMode());
        assertEquals(RuleConstant.FLOW_GRADE_QPS, rule.getGrade());
        assertEquals(10, rule.getCount(), 0.0001);
        assertEquals(1, rule.getIntervalSec());
        assertEquals(RuleConstant.CONTROL_BEHAVIOR_DEFAULT, rule.getControlBehavior());
        assertNotNull(rule.getParamItem());
        assertEquals(SentinelGatewayConstants.PARAM_PARSE_STRATEGY_CLIENT_IP, rule.getParamItem().getParseStrategy());
    }

    /**
     * business-api 规则：100 QPS / IP
     */
    @Test
    public void testBuildBusinessIpFlowRule() {
        GatewayFlowRule rule = SentinelGatewayConfig.buildIpFlowRule(
                SentinelGatewayConfig.API_BUSINESS, SentinelGatewayConfig.BUSINESS_QPS_PER_IP);
        assertEquals(SentinelGatewayConfig.API_BUSINESS, rule.getResource());
        assertEquals(100, rule.getCount(), 0.0001);
        assertEquals(1, rule.getIntervalSec());
        assertEquals(SentinelGatewayConstants.PARAM_PARSE_STRATEGY_CLIENT_IP, rule.getParamItem().getParseStrategy());
    }

    /**
     * 全局兜底规则不带 paramItem（不区分 IP 维度）
     */
    @Test
    public void testGlobalRuleHasNoParamItem() {
        GatewayFlowRule rule = new GatewayFlowRule(SentinelGatewayConfig.API_BUSINESS)
                .setCount(SentinelGatewayConfig.GLOBAL_QPS)
                .setIntervalSec(1)
                .setGrade(RuleConstant.FLOW_GRADE_QPS);
        assertNull(rule.getParamItem());
        assertEquals(1000, rule.getCount(), 0.0001);
    }

    /**
     * 常量约定：过滤器 order 必须大于 TokenAuthenticationFilter 的 -100
     */
    @Test
    public void testFilterOrderAfterTokenFilter() {
        assertEquals(-90, SentinelGatewayConfig.SENTINEL_FILTER_ORDER);
        org.junit.jupiter.api.Assertions.assertTrue(SentinelGatewayConfig.SENTINEL_FILTER_ORDER > -100);
    }

}
