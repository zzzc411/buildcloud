package com.buildcloud.material.framework.cache.config;

import com.buildcloud.material.framework.cache.core.MaterialBloomFilter;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 布隆过滤器 Bean 装配
 *
 * 为什么单独一个配置类而不是在 {@link MaterialBloomFilter} 上加 {@code @Component}：
 * 1. 构造依赖（RedissonClient + 配置）显式可见，单测可以直接 {@code new} 出来，
 *    不需要启动 Spring 容器（这是"可测试性"维度最直接的收益）；
 * 2. 与 `ReconcileProperties`/`MaterialCacheProperties` 同为 `@Component` 的配置类不同：
 *    那个是纯 POJO，这个持有线程池，**生命周期需要 Spring 管理**（`@PreDestroy`），
 *    由配置类声明为 `@Bean` 是基座同款写法（见 `YudaoLock4jConfiguration`）。
 *
 * @author buildcloud
 */
@Configuration(proxyBeanMethods = false)
public class MaterialBloomFilterConfiguration {

    @Bean
    public MaterialBloomFilter materialBloomFilter(RedissonClient redissonClient,
                                                   MaterialCacheProperties properties) {
        return new MaterialBloomFilter(redissonClient, properties);
    }

}
