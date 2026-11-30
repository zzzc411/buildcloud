package com.buildcloud.material.framework.security.config;

import cn.iocoder.yudao.framework.security.config.AuthorizeRequestsCustomizer;
import com.buildcloud.material.controller.seata.SeataDemoController;
import com.buildcloud.material.enums.ApiConstants;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;

/**
 * 物料管理模块的 Security 配置：在基座「默认必须认证」的兜底规则之前，追加本模块的白名单
 */
@Configuration(proxyBeanMethods = false, value = "materialSecurityConfiguration")
public class SecurityConfiguration {

    @Bean("materialAuthorizeRequestsCustomizer")
    public AuthorizeRequestsCustomizer authorizeRequestsCustomizer() {
        return new AuthorizeRequestsCustomizer() {

            @Override
            public void customize(AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry registry) {
                // Swagger 接口文档
                registry.requestMatchers("/v3/api-docs/**").permitAll()
                        .requestMatchers("/webjars/**").permitAll()
                        .requestMatchers("/swagger-ui").permitAll()
                        .requestMatchers("/swagger-ui/**").permitAll();
                // Druid 监控
                registry.requestMatchers("/druid/**").permitAll();
                // Spring Boot Actuator 的安全配置
                registry.requestMatchers("/actuator").permitAll()
                        .requestMatchers("/actuator/**").permitAll();
                // RPC 服务的安全配置（内网直连；网关已剔除外部伪造的 login-user 等内部头）
                registry.requestMatchers(ApiConstants.PREFIX + "/**").permitAll();
                // 健康检查：验证网关路由与 Nacos 注册链路
                registry.requestMatchers(buildAdminApi("/buildcloud-material/health")).permitAll();
                // Seata 演示接口（W6-P1）：**刻意单独一行、默认注释掉**。
                // 打开它 = 开放「任意扣库存 + 写成本」的无鉴权入口，只允许在本地联调时临时打开；
                // 与 buildcloud.material.seata-demo.enabled 共同构成两道闸（见 SeataDemoController）。
                // registry.requestMatchers(SeataDemoController.PATH_PREFIX + "/**").permitAll();
            }

        };
    }

}
