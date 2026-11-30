package com.buildcloud.material.service.protection;

import com.buildcloud.material.dal.mysql.material.MaterialMapper;
import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import com.buildcloud.material.framework.cache.core.MaterialBloomFilter;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Collection;

/**
 * 物料布隆过滤器的启动初始化（`bf:material` 从 DB 全量重建）
 *
 * ========== 为什么挂在 ApplicationReadyEvent 上，而不是 @PostConstruct ==========
 *
 * `@PostConstruct` 阶段**数据源与事务基础设施未必就绪**（Druid 在单元测试配置里是
 * `async-init: true` 异步初始化），而且一旦重建失败会**阻断整个应用启动**——
 * 而布隆过滤器是**优化层**（失败的表现只是"少挡了一层穿透"，两级缓存与 DB 仍然正确）。
 * 挂在 `ApplicationReadyEvent` 上：应用已经能对外提供服务，重建在后台跑完即生效。
 *
 * 但要如实记录代价：**应用刚启动的几十秒里 `bf:material` 是空的**，
 * 此时 `MaterialBloomFilter#mightContain` 会判"未就绪"并**放弃拦截**（见该类注释），
 * 宁可打 DB 也不误杀真实物料——这是有意的安全侧设计，不是遗漏。
 *
 * ========== 多实例与阻塞 ==========
 *
 * 重建用 Redisson 分布式锁串行（见 `MaterialBloomFilter#rebuild`），
 * 抢不到锁的实例直接跳过（另一个实例已经/正在建，共享同一个 Redis key）。
 * **不阻塞 Spring 启动线程**是刻意的：重建百万条物料要几十秒，
 * 阻塞会拖慢发布与滚动升级（K8s 的 readinessProbe 会因此超时）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class MaterialBloomFilterInitializer {

    @Resource
    private MaterialBloomFilter materialBloomFilter;

    @Resource
    private MaterialMapper materialMapper;

    @Resource
    private MaterialCacheProperties properties;

    /**
     * 应用就绪后重建布隆过滤器（异步，不阻塞启动）
     *
     * @param event 就绪事件（只为触发时机，不使用其内容）
     */
    @EventListener(ApplicationReadyEvent.class)
    public void rebuildOnStartup(ApplicationReadyEvent event) {
        if (!properties.getBloom().isEnabled() || !properties.getBloom().isRebuildOnStartup()) {
            log.warn("[rebuildOnStartup][布隆过滤器重建被配置关闭 enabled={} rebuildOnStartup={}]",
                    properties.getBloom().isEnabled(), properties.getBloom().isRebuildOnStartup());
            return;
        }
        Thread thread = new Thread(this::rebuild, "material-bloom-init");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 执行重建（供启动事件与运维接口/单测直接调用）
     *
     * @return 写入的 id 总数；-1 表示跳过/失败
     */
    public long rebuild() {
        try {
            long total = materialBloomFilter.rebuild((offset, limit) -> {
                // 分批查 id：只 select 主键列，不 select 整行（百万行整行对象会撑爆客户端内存）
                Collection<Long> ids = materialMapper.selectIdBatch(offset, limit);
                return ids;
            });
            log.info("[rebuild][bf:material 初始化结束，写入 {} 条]", total);
            return total;
        } catch (Exception e) {
            // 重建失败不能阻断服务：打 error 留给运维，读路径回填兜底（见 MaterialServiceImpl#getMaterial）
            log.error("[rebuild][bf:material 初始化失败，将由读路径回填兜底]", e);
            return -1;
        }
    }

}
