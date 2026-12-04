package cn.iocoder.yudao.gateway.framework.sentinel;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.alibaba.csp.sentinel.adapter.gateway.sc.SentinelGatewayFilter;
import com.alibaba.csp.sentinel.adapter.gateway.sc.exception.SentinelGatewayBlockExceptionHandler;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SentinelGatewayConfig} 装配开关的单元测试（本地无 Nacos 时必须降级启动）
 *
 * @author 筑云
 */
public class SentinelGatewayConfigEnabledTest {

    /**
     * 开关默认（不配置）时应装配：matchIfMissing = true。
     * 用 ApplicationContextRunner 验证 @ConditionalOnProperty 元数据；
     * SentinelGatewayConfig 构造所需的 ViewResolver/ServerCodecConfigurer 由 mock bean 提供。
     */
    @Test
    public void testEnabledByDefault() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(SentinelGatewayConfig.class, WebMockConfig.class)
                .run(ctx -> org.junit.jupiter.api.Assertions.assertTrue(ctx.containsBean("sentinelGatewayConfig")));
    }

    /**
     * 开关显式关闭时，SentinelGatewayConfig 不得装配（本地无 Nacos 一键关闭）
     */
    @Test
    public void testDisabledWhenPropertyFalse() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withPropertyValues("buildcloud.sentinel.enabled=false")
                .withUserConfiguration(SentinelGatewayConfig.class, WebMockConfig.class)
                .run(ctx -> {
                    org.junit.jupiter.api.Assertions.assertFalse(ctx.containsBean("sentinelGatewayConfig"));
                    org.junit.jupiter.api.Assertions.assertFalse(ctx.containsBean("sentinelGatewayFilter"));
                });
    }

    /**
     * 直接实例化配置类（模拟无 Nacos 环境）：初始化（@PostConstruct）中 NacosDataSource 连接失败必须被吞掉，只 warn
     */
    @Test
    public void testInitToleratesMissingNacos() {
        SentinelGatewayConfig config = new SentinelGatewayConfig();
        config.init(); // 手动触发 @PostConstruct 逻辑（@Value 字段为 null，走降级分支）
        assertNotNull(config);
        // 规则已经以内置值生效（Nacos 失败降级为内置规则）
        assertTrue(com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayRuleManager.getRules().size() >= 3);
        // Block handler 已注册
        assertNotNull(com.alibaba.csp.sentinel.adapter.gateway.sc.callback.GatewayCallbackManager.getBlockHandler());
    }

    /**
     * 提供 SentinelGatewayConfig 构造所需的 WebFlux 环境 bean（ViewResolver + ServerCodecConfigurer）
     */
    @Configuration(proxyBeanMethods = false)
    public static class WebMockConfig {
        @Bean
        public org.springframework.web.reactive.result.view.ViewResolver viewResolver() {
            // 空 ViewResolver 即可，SentinelGatewayBlockExceptionHandler 只需 List<ViewResolver> 非空
            return (viewName, locale) -> reactor.core.publisher.Mono.empty();
        }

        @Bean
        public org.springframework.http.codec.ServerCodecConfigurer serverCodecConfigurer() {
            return org.springframework.http.codec.ServerCodecConfigurer.create();
        }
    }

}
