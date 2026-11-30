package com.buildcloud.material.framework.cache.config;

import com.buildcloud.material.framework.cache.core.MaterialCacheKeys;
import com.buildcloud.material.framework.cache.core.SingleKeyCache;
import com.buildcloud.material.framework.cache.core.TwoLevelCache;
import com.buildcloud.material.dal.dataobject.category.MaterialCategoryDO;
import com.buildcloud.material.dal.dataobject.material.MaterialDO;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 两级缓存 Bean 装配（spec v1.2 §6.2）
 *
 * 两个缓存实例：物料（按 id 一对一）与物料目录树（全量单 key）。
 * 分别命名是为了日志/线程名可区分——排查"是物料缓存还是目录缓存在等锁"时，
 * 线程名 `material-cache-rebuild-material` / `material-cache-rebuild-catalog` 一眼可辨。
 *
 * @author buildcloud
 */
@Configuration(proxyBeanMethods = false)
public class MaterialCacheConfiguration {

    /**
     * 物料两级缓存（`pm:material:{id}`）
     *
     * @param redissonClient Redisson
     * @param properties     配置
     * @return 两级缓存
     */
    @Bean
    public TwoLevelCache<MaterialDO> materialTwoLevelCache(RedissonClient redissonClient,
                                                           MaterialCacheProperties properties) {
        return new TwoLevelCache<>("material", redissonClient, properties);
    }

    /**
     * 物料目录树缓存（`pm:catalog:all`）
     *
     * 载荷用数组 `MaterialCategoryDO[]` 而不是 `List<MaterialCategoryDO>`：
     * Redis 的 JSON 反序列化（Jackson）对泛型集合需要显式 `TypeReference`，
     * 而数组的运行时类型是具体的（`MaterialCategoryDO[]`），Redisson 的
     * `RBucket<MaterialCategoryDO[]>` 能直接还原。数组 → List 的转换由
     * `MaterialCacheService` 负责（`Arrays.asList`），只发生一次、成本可忽略。
     *
     * @param redissonClient Redisson
     * @param properties     配置
     * @return 单 key 缓存
     */
    @Bean
    public SingleKeyCache<MaterialCategoryDO[]> materialCatalogCache(RedissonClient redissonClient,
                                                                     MaterialCacheProperties properties) {
        return new SingleKeyCache<>("catalog", MaterialCacheKeys.catalogAll(), MaterialCacheKeys.catalogAllNull(),
                redissonClient, properties);
    }

}
