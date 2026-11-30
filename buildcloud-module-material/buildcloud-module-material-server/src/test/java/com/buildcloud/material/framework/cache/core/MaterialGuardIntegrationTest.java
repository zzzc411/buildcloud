package com.buildcloud.material.framework.cache.core;

import cn.iocoder.yudao.framework.redis.config.YudaoRedisAutoConfiguration;
import com.buildcloud.material.dal.mysql.category.MaterialCategoryMapper;
import com.buildcloud.material.dal.mysql.material.MaterialMapper;
import com.buildcloud.material.dal.dataobject.material.MaterialDO;
import com.buildcloud.material.enums.ErrorCodeConstants;
import com.buildcloud.material.framework.cache.config.MaterialBloomFilterConfiguration;
import com.buildcloud.material.framework.cache.config.MaterialCacheConfiguration;
import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import com.buildcloud.material.framework.cache.service.MaterialCacheService;
import com.buildcloud.material.service.protection.HotspotRateLimiter;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.spring.starter.RedissonAutoConfigurationV2;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 防护三件套的**集成测试**（真连 Redis 127.0.0.1:16379，验证"语义"而不是"控制流"）
 *
 * ========== 与两个单测类的分工（不要重复，也不要互相替代） ==========
 *
 * | 类 | 覆盖 | 是否需要 Redis |
 * | --- | --- | --- |
 * | {@code TwoLevelCacheTest} | 并发只回源 1 次、TTL 抖动、逻辑过期（内存替身） | 否 |
 * | {@code MaterialBloomFilterTest} / {@code HotspotRateLimiterTest} | BF 未就绪放行、限流错误码（Mockito） | 否 |
 * | **本类** | **真实 Redis 上的** BF 误判率、漏判率、Lua 固定窗口计数、两级缓存跨实例可见 | **是** |
 *
 * 为什么必须有真 Redis 那一层：布隆过滤器的误判率是**算法 + 参数**的产物，
 * Mockito 替身永远给"精确的 contains"，测不到真实位图的假阳性；
 * Lua 脚本的 `INCR + EXPIRE` 语义也只有真 Redis 才能验证（Mockito 只会复述我写的行为）。
 *
 * ========== 环境门禁（L3-16 修正版） ==========
 *
 * 用 `System.getProperty(name, System.getenv(name))` **同时兼容** `-D` 系统属性与 `cmd set`
 * 环境变量（L3-16 的根治建议）。探活失败时**跳过**（`@EnabledIf`），
 * 汇报里必须贴 skipped 数并解释——不许把"跳过"说成"通过"。
 *
 * 注入方式（L3-16 方式 A）：
 * `cmd /c "set BC_TEST_REDIS_PASSWORD=<pw>&& mvn ... test"`。
 *
 * ========== 隔离纪律（L3-9 同源：不动别人的数据） ==========
 *
 * - **绝不 FLUSHDB**（共享 Redis 上那是破坏性操作，会清掉别的服务/别的 worker 的数据）；
 * - 每个用例用独立 id 段（`9_100_000 + 时间戳低位`）+ 独立的 key，前后只删自己那几个 key；
 * - BF 用**独立的过滤器 key**（`bf:material:test:{runId}`）而不是生产的 `bf:material`，
 *   避免测试污染生产过滤器（那会让"物料不存在"的判定在生产上失真）。
 *
 * @author buildcloud
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        classes = MaterialGuardIntegrationTest.Application.class)
@ActiveProfiles("unit-test")
@TestPropertySource(properties = {
        "spring.data.redis.host=${BC_TEST_REDIS_HOST:127.0.0.1}",
        "spring.data.redis.port=${BC_TEST_REDIS_PORT:16379}",
        "spring.data.redis.password=${BC_TEST_REDIS_PASSWORD:}",
        "spring.main.lazy-initialization=false",
        // 每个用例的限流阈值单独设置（用独立的 materialId，互不影响）
        "buildcloud.material.cache.hotspot-rate-limit.count=5",
        "buildcloud.material.cache.hotspot-rate-limit.window-seconds=2",
        "buildcloud.material.cache.bloom.rebuild-on-startup=false",
        "buildcloud.material.cache.logical-ttl-seconds=300",
        "buildcloud.material.cache.ttl-seconds=600",
        "buildcloud.material.cache.ttl-jitter-seconds=60",
        "buildcloud.material.cache.null-value-ttl-seconds=60"
})
@EnabledIf("redisAvailable")
public class MaterialGuardIntegrationTest {

    /**
     * 只装配 Redis + 保护/缓存组件；Mapper 全部 mock（本类验证的是"有没有打 DB"，不是 SQL）
     */
    @Import({
            YudaoRedisAutoConfiguration.class,
            RedisAutoConfiguration.class,
            RedissonAutoConfigurationV2.class,
            MaterialCacheProperties.class,
            MaterialBloomFilterConfiguration.class,
            MaterialCacheConfiguration.class,
            MaterialCacheService.class,
            HotspotRateLimiter.class
    })
    public static class Application {
    }

    /**
     * 每次运行一个独立 id 段（避免与他人/历史数据撞）
     */
    private static final String RUN_ID = String.valueOf(System.currentTimeMillis() % 1_000_000L);

    private static final long ID_BASE = 9_200_000L + Long.parseLong(RUN_ID) * 10L;

    /**
     * 测试专用的"空"布隆过滤器 key（已初始化但不含任何 id）
     *
     * 为什么默认把示例指向它：生产的 `bf:material` 里有真实物料，若测试 id 恰好被
     * 误判（1% 概率）或被之前的用例写入，用例会**随机红**。指到一个每次重置的空过滤器，
     * 用例才是可重复的（deterministic）。专门验证 BF 的用例会临时覆盖这个 key。
     */
    private static final String EMPTY_BLOOM_KEY = "bf:material:test:empty:" + RUN_ID;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private MaterialBloomFilter materialBloomFilter;

    @Resource
    private HotspotRateLimiter hotspotRateLimiter;

    @Resource
    private MaterialCacheProperties properties;

    @MockBean
    private com.buildcloud.material.dal.mysql.material.MaterialMapper materialMapperMock;

    @MockBean
    private com.buildcloud.material.dal.mysql.category.MaterialCategoryMapper materialCategoryMapperMock;

    /**
     * 本用例自己创建的 key（结束时只删这些）
     */
    private final Map<String, Boolean> ownedKeys = new ConcurrentHashMap<>();

    @BeforeEach
    public void setUp() {
        ownedKeys.clear();
        // 每个用例前重置 mock：否则上一个用例的 stub（如 existsId 有值）会带进来，
        // 让"不存在"的用例悄悄变绿（本用例第一版就踩到：missingId 返回了上一轮的对象）
        Mockito.reset(materialMapperMock, materialCategoryMapperMock);
        // 生产 bf:material 不参与测试：默认把它指到一个"一定不存在"的已初始化空过滤器，
        // 只有专门验证 BF 的用例才会覆盖它
        // 每个用例**重建**一次空过滤器：`bf:material:test:empty:{RUN_ID}` 是同一个 JVM 内所有
        // 用例共享的 key，若前一个用例往里 add 过 id，后一个用例就会**随机被杀**（W5-P5 实测：
        // 这条不做，缓存用例会时绿时红）。`delete + tryInit` 是幂等的，成本 O(1)。
        properties.getBloom().setKey(EMPTY_BLOOM_KEY);
        redissonClient.getBloomFilter(EMPTY_BLOOM_KEY).delete();
        redissonClient.<Long>getBloomFilter(EMPTY_BLOOM_KEY).tryInit(1_000L, 0.01D);
        // 注意：这里**不**登记到 ownedKeys —— 过滤器由 tearDown 单独 delete（见 tearDown）
    }

    @AfterEach
    public void tearDown() {
        // 恢复生产 key：避免同 Spring 上下文里排在后面的用例拿到测试过滤器
        properties.getBloom().setKey("bf:material");
        redissonClient.getBloomFilter(EMPTY_BLOOM_KEY).delete();
        ownedKeys.keySet().forEach(key -> {
            try {
                redissonClient.getBucket(key).delete();
            } catch (Exception ignore) {
                // 清理失败不影响用例结果
            }
        });
    }

    /**
     * 探测本机 Redis 是否可用（**兼容 `-D` 系统属性与 `set` 环境变量**，见 L3-16）
     *
     * @return 可用返回 true
     */
    static boolean redisAvailable() {
        String host = env("BC_TEST_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(env("BC_TEST_REDIS_PORT", "16379"));
        String password = env("BC_TEST_REDIS_PASSWORD", "");
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1000);
            if (!password.isEmpty()) {
                socket.getOutputStream().write(("AUTH " + password + "\r\n").getBytes());
                socket.getInputStream().read(new byte[64]);
            }
            socket.getOutputStream().write("PING\r\n".getBytes());
            byte[] buf = new byte[64];
            int len = socket.getInputStream().read(buf);
            return new String(buf, 0, Math.max(len, 0)).contains("PONG");
        } catch (Exception e) {
            return false;
        }
    }

    private static String env(String name, String defaultValue) {
        return System.getProperty(name, System.getenv(name) != null ? System.getenv(name) : defaultValue);
    }

    // ========== 一、布隆过滤器（真 Redis：误判率 + 漏判率） ==========

    @Test
    public void testBloomFilter_realRedis_falseNegativeIsZeroAndFalsePositiveWithinBounds() {
        String key = "bf:material:test:" + RUN_ID;
        ownedKeys.put(key, Boolean.TRUE);
        RBloomFilter<Long> filter = redissonClient.getBloomFilter(key);
        filter.delete();
        long expected = 10_000L;
        double fp = 0.01D;
        assertTrue(filter.tryInit(expected, fp), "tryInit 应成功");

        // 插入 10000 个 id
        for (long id = 0; id < expected; id++) {
            filter.add(id);
        }
        // ① **漏判率必须为 0**（布隆过滤器的正确性前提：已插入的一定返回 true）
        for (long id = 0; id < expected; id++) {
            assertTrue(filter.contains(id), "已插入的 id 必须返回 true（否则会把真实物料误判为不存在）：" + id);
        }
        // ② 误判率上界：用 10000 个**未插入**的 id 统计假阳性，要求 <= 配置值（加一点统计余量）
        int falsePositive = 0;
        int sample = 10_000;
        for (long id = 1_000_000L; id < 1_000_000L + sample; id++) {
            if (filter.contains(id)) {
                falsePositive++;
            }
        }
        double measured = (double) falsePositive / sample;
        assertTrue(measured <= fp * 2, "实测误判率应 <= 2 倍配置值（配置 " + fp + "，实测 " + measured + "）");
        System.out.printf("[BF 真 Redis] expectedInsertions=%d 实际插入=%d 位图 bits=%d hash 次数=%d "
                        + "漏判=0/%d 假阳性=%d/%d=%.4f%%（配置 %.2f%%）%n",
                expected, filter.count(), filter.getSize(), filter.getHashIterations(),
                (int) expected, falsePositive, sample, measured * 100, fp * 100);
    }

    @Test
    public void testBloomFilter_mightContain_realRedis_afterRebuild() {
        // rebuild 走真 Redis：指到独立的 key，避免污染生产 bf:material
        String key = "bf:material:test:rb:" + RUN_ID;
        ownedKeys.put(key, Boolean.TRUE);
        properties.getBloom().setKey(key);
        try {
            long total = materialBloomFilter.rebuild((offset, limit) -> {
                if (offset >= 30) {
                    return Collections.emptyList();
                }
                return InMemoryRedisson.ids(ID_BASE + offset, Math.min(limit, 30 - offset));
            });
            assertEquals(30, total, "应写入 30 条");
            assertTrue(materialBloomFilter.isReady(), "rebuild 后过滤器应就绪");
            assertTrue(materialBloomFilter.mightContain(ID_BASE), "已写入的 id 应判为可能存在");
            // 误判方向检查：一个明显不同的 id 应被判为**一定不存在**
            assertFalse(materialBloomFilter.mightContain(ID_BASE + 100_000L),
                    "未写入的 id 应判为一定不存在（可被拦截）");
            System.out.printf("[BF rebuild 真 Redis] 写入 %d 条，key=%s，ready=%b%n",
                    total, key, materialBloomFilter.isReady());
        } finally {
            // 恢复生产 key（同 Spring 上下文的下一个用例仍要用 bf:material）
            properties.getBloom().setKey("bf:material");
        }
    }

    // ========== 二、热点限流（真 Redis：Lua 固定窗口计数） ==========

    @Test
    public void testHotspotRateLimit_realRedis_fixedWindowCountsAndRejects() {
        long materialId = ID_BASE + 7;
        String key = HotspotRateLimiter.materialKey(materialId);
        ownedKeys.put(key, Boolean.TRUE);
        redissonClient.getBucket(key).delete();
        try {
            // 配置是 5 次 / 2 秒
            for (int i = 1; i <= 5; i++) {
                assertTrue(hotspotRateLimiter.tryAcquire(materialId), "第 " + i + " 次应放行（阈值 5）");
                assertEquals(String.valueOf(i), redissonClient.getBucket(key, StringCodec.INSTANCE).get(),
                        "Redis 里的计数应等于第几次请求（Lua INCR 语义）");
            }
            long ttl = redissonClient.getBucket(key, StringCodec.INSTANCE).remainTimeToLive();
            assertTrue(ttl > 0 && ttl <= 2_000, "固定窗口 key 的 TTL 应 <= 2 秒，实际=" + ttl);

            assertFalse(hotspotRateLimiter.tryAcquire(materialId), "第 6 次应被限流");
            assertEquals("6", redissonClient.getBucket(key, StringCodec.INSTANCE).get(),
                    "被限流时计数仍应递增（否则窗口内超限次数被吞掉，无法做告警统计）");

            // 超限时 acquireOrThrow 抛业务错误码
            cn.iocoder.yudao.framework.common.exception.ServiceException ex =
                    org.junit.jupiter.api.Assertions.assertThrows(
                            cn.iocoder.yudao.framework.common.exception.ServiceException.class,
                            () -> hotspotRateLimiter.acquireOrThrow(materialId));
            assertEquals(ErrorCodeConstants.MATERIAL_RATE_LIMITED.getCode(), (int) ex.getCode(),
                    "应抛 1-102-100-000");
            System.out.printf("[限流 真 Redis] 5 次放行、第 6 次拦截，key=%s 计数=6 TTL=%dms，错误码=%d%n",
                    key, ttl, ex.getCode());

            // 换个 materialId 不受影响（按物料维度隔离）
            long otherId = ID_BASE + 8;
            ownedKeys.put(HotspotRateLimiter.materialKey(otherId), Boolean.TRUE);
            assertTrue(hotspotRateLimiter.tryAcquire(otherId), "不同物料应各自计数");
        } finally {
            redissonClient.getBucket(key).delete();
        }
    }

    @Test
    public void testHotspotRateLimit_realRedis_windowExpiresAndAllowsAgain() throws Exception {
        long materialId = ID_BASE + 9;
        String key = HotspotRateLimiter.materialKey(materialId);
        ownedKeys.put(key, Boolean.TRUE);
        properties.getHotspotRateLimit().setCount(1);
        properties.getHotspotRateLimit().setWindowSeconds(1);
        try {
            assertTrue(hotspotRateLimiter.tryAcquire(materialId), "第 1 次放行");
            assertFalse(hotspotRateLimiter.tryAcquire(materialId), "同窗口第 2 次被限流");
            // 等窗口过期（1 秒）
            Thread.sleep(1_300);
            assertTrue(hotspotRateLimiter.tryAcquire(materialId),
                    "窗口过期后应重新放行（防止 key 永不过期导致**永久限流**）");
            System.out.println("[限流 真 Redis] 窗口 1s 过期后重新放行 —— 证明 EXPIRE 生效，不会永久限流");
        } finally {
            properties.getHotspotRateLimit().setCount(5);
            properties.getHotspotRateLimit().setWindowSeconds(2);
            redissonClient.getBucket(key).delete();
        }
    }

    // ========== 三、两级缓存（真 Redis：二级缓存跨实例可见 + 空值哨兵） ==========

    @Test
    public void testMaterialCache_realRedis_secondLevelHitAndNullSentinel() {
        long existsId = ID_BASE + 11;
        long missingId = ID_BASE + 12;
        own(com.buildcloud.material.framework.cache.core.MaterialCacheKeys.material(existsId));
        own(com.buildcloud.material.framework.cache.core.MaterialCacheKeys.materialNull(existsId));
        own(com.buildcloud.material.framework.cache.core.MaterialCacheKeys.material(missingId));
        own(com.buildcloud.material.framework.cache.core.MaterialCacheKeys.materialNull(missingId));

        // 【W5-P5 诊断结论】这里**必须**把 bf:material 指到一个**包含** existsId 的过滤器。
        // 上一版把示例默认指到"空过滤器"，本来想避免误判，结果 `mightContain=false` →
        // `getMaterial` 在 BF 这一步就返回了 null（**正确行为**），用例却断言"应返回对象"，
        // 红的原因完全不在它想验证的地方。教训：**验证缓存的用例必须让 BF 放行**；
        // "空过滤器会让所有 id 被拦截"这一点本身另有用例（testMaterialCache_bloomReject_neverTouchesMapper）覆盖。
        String bloomKey = "bf:material:test:cache:" + RUN_ID;
        ownedKeys.put(bloomKey, Boolean.TRUE);
        redissonClient.getBloomFilter(bloomKey).delete();
        redissonClient.<Long>getBloomFilter(bloomKey).tryInit(1_000L, 0.01D);
        redissonClient.<Long>getBloomFilter(bloomKey).add(existsId);
        redissonClient.<Long>getBloomFilter(bloomKey).add(missingId);
        properties.getBloom().setKey(bloomKey);
        when(materialMapperMock.selectById(existsId)).thenReturn(material(existsId));
        when(materialMapperMock.selectById(missingId)).thenReturn(null);

        MaterialCacheService cacheService = cacheService();
        // 前置断言（而不是"静默返回 null 再看 NPE"）：BF 必须放行，否则本用例验证的对象不是缓存
        assertTrue(materialBloomFilter.mightContain(existsId),
                "前置条件：bf 应放行 existsId（否则 getMaterial 会在 BF 处返回 null，本用例失去意义）");

        // ① 第一次：回源 DB 1 次
        MaterialDO first = cacheService.getMaterial(existsId);

        assertEquals(existsId, first.getId());
        verify(materialMapperMock, times(1)).selectById(existsId);
        // ② 二级缓存里应有一份带逻辑过期时间的值
        com.buildcloud.material.framework.cache.core.LogicalExpireValue<?> remote =
                (com.buildcloud.material.framework.cache.core.LogicalExpireValue<?>) redissonClient
                        .getBucket(com.buildcloud.material.framework.cache.core.MaterialCacheKeys.material(existsId)).get();
        assertTrue(remote != null, "回源后二级缓存应有值");
        assertTrue(remote.getLogicalExpireAt() > System.currentTimeMillis(),
                "逻辑过期时间应大于当前时间");
        long ttl = redissonClient.getBucket(
                com.buildcloud.material.framework.cache.core.MaterialCacheKeys.material(existsId)).remainTimeToLive();
        assertTrue(ttl >= 599_000 && ttl <= 660_000, "物理 TTL 应为 600s +[0,60]s 抖动，实际=" + ttl);

        // ③ 清一级缓存（模拟"另一个实例"）：第二次仍不应回源 DB（走二级缓存）
        cacheService.clearLocalCacheForTest();
        MaterialDO second = cacheService.getMaterial(existsId);
        assertEquals(existsId, second.getId());
        verify(materialMapperMock, times(1)).selectById(existsId);

        // ④ 不存在的 id：写空值哨兵，第二次不打 DB
        assertNull(cacheService.getMaterial(missingId));
        verify(materialMapperMock, times(1)).selectById(missingId);
        long nullTtl = redissonClient.getBucket(
                com.buildcloud.material.framework.cache.core.MaterialCacheKeys.materialNull(missingId)).remainTimeToLive();
        assertTrue(nullTtl > 0 && nullTtl <= 60_000, "空值哨兵 TTL 应 <= 60s，实际=" + nullTtl);
        cacheService.clearLocalCacheForTest();
        assertNull(cacheService.getMaterial(missingId));
        verify(materialMapperMock, times(1)).selectById(missingId);
        System.out.printf("[两级缓存 真 Redis] 二次查询未回源 DB（二级命中），物理 TTL=%dms，空值哨兵 TTL=%dms%n",
                ttl, nullTtl);
    }

    @Test
    public void testMaterialCache_bloomReject_neverTouchesMapper() {
        long missingId = ID_BASE + 21;
        // 布隆过滤器说"一定不存在"：本用例把生产 key 指到一个**已初始化但为空**的过滤器
        String key = "bf:material:test:empty:" + RUN_ID;
        ownedKeys.put(key, Boolean.TRUE);
        redissonClient.getBloomFilter(key).delete();
        redissonClient.<Long>getBloomFilter(key).tryInit(1_000L, 0.01D);
        properties.getBloom().setKey(key);
        try {
            MaterialCacheService cacheService = cacheService();
            assertNull(cacheService.getMaterial(missingId), "BF 判不存在时应返回 null");
            // **核心断言：一次 Mapper 都没调**（证明"没打 DB"）
            verify(materialMapperMock, Mockito.never()).selectById(missingId);
            verify(materialMapperMock, Mockito.never()).selectById(any());
            System.out.printf("[BF 拦截 真 Redis] materialId=%d 被布隆过滤器拦截，Mapper 调用次数=0%n", missingId);
        } finally {
            properties.getBloom().setKey("bf:material");
        }
    }

    // ========== 工具 ==========

    private void own(String key) {
        ownedKeys.put(key, Boolean.TRUE);
    }

    /**
     * 直接 `new` 一个门面并注入依赖，而不是从容器里取
     *
     * 理由：{@code MaterialCacheService} 在完整上下文里是一个 `@Component`，
     * 但本测试的 `@Import` 里没有 Mapper 的实际实现（只有 mock），
     * 用 `new + 反射注入` 可以**精确控制**它拿到的是哪几个替身，
     * 也避免"容器里有第二个实例"这类陷阱。@author buildcloud 的现有测试
     * （如 `StockPredicateServiceIntegrationTest`）对纯组件也用过同样手法。
     */
    private MaterialCacheService cacheService() {
        MaterialCacheService service = new MaterialCacheService();
        inject(service, "materialTwoLevelCache", applicationContext.getBean(
                "materialTwoLevelCache", com.buildcloud.material.framework.cache.core.TwoLevelCache.class));
        inject(service, "materialCatalogCache", applicationContext.getBean(
                "materialCatalogCache", com.buildcloud.material.framework.cache.core.SingleKeyCache.class));
        inject(service, "materialBloomFilter", materialBloomFilter);
        inject(service, "properties", properties);
        // 【W5-P5 实测坑】不能把 `@MockBean` 声明的字段直接注进去：`@MockBean` 会用 CGLIB Proxy
        // **替换上下文里的 Bean**，而测试类自己的字段仍然是那个 mock 对象；Proxy 并不知道
        // 我对 mock 打的桩 → 注入 Proxy 时会"桩丢了、静默返回 null"。
        // 正确做法是**从容器里按名字取**（容器里那个就是配置好链路的 mock bean）。
        // 用 `getBean(类型)` 而不是 `getBean(名字)`：`@MockBean` 注册的 bean 名是
        // `com.buildcloud.material.dal.mysql.material.MaterialMapper#0`（带 #序号），
        // 按简单名取会 NoSuchBeanDefinitionException。按类型取到的正是被替换后的那个。
        inject(service, "materialMapper", applicationContext.getBean(MaterialMapper.class));
        inject(service, "materialCategoryMapper", applicationContext.getBean(MaterialCategoryMapper.class));
        inject(service, "hotspotRateLimiter", hotspotRateLimiter);
        return service;
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("注入字段失败：" + fieldName, e);
        }
    }

    @Resource
    private org.springframework.context.ApplicationContext applicationContext;

    private static MaterialDO material(Long id) {
        MaterialDO material = new MaterialDO();
        material.setId(id);
        material.setMaterialNo("MT-IT-" + id);
        material.setName("集成测试物料");
        material.setUnit("吨");
        material.setStatus(0);
        return material;
    }

}
