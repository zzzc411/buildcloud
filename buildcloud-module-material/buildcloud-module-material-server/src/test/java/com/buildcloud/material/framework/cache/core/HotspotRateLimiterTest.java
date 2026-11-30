package com.buildcloud.material.framework.cache.core;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import com.buildcloud.material.service.protection.HotspotRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link HotspotRateLimiter} 的单测（不连 Redis，用脚本替身验证"超阈值 → 友好错误码"这条验收）
 *
 * ========== 断言分层（每一层对应一条实际风险） ==========
 *
 * | 用例 | 断言 | 防的是什么 |
 * | --- | --- | --- |
 * | {@code testExceedLimit_shouldThrowFriendlyErrorCode} | 超限抛 **1-102-100-000** | 验收原话"限流触发返回友好错误码"，而不是 500/原始异常 |
 * | {@code testWithinLimit_shouldPass} | 未超限放行 | "永久限流"（Lua 里 EXPIRE 写错的典型症状） |
 * | {@code testRedisFails_shouldDegradeToPass} | Redis 异常 → 放行 | 限流变成可用性单点 |
 * | {@code testInvalidConfig_shouldThrow} | 配置非法 → 抛错 | 配置错误静默放行 = 限流悄悄失效 |
 * | {@code testScriptContent_syncedWithRepoCopy} | 两份 Lua 副本逐字节一致 | "文档里的脚本"与"真跑的脚本"分叉（W5-P1 同款纪律） |
 *
 * 脚本替身用 Mockito `doAnswer` 而不是 `thenAnswer`：`eval` 在接口上**重载了 8 个签名**，
 * 用 `doAnswer(...).when(script).eval(...)` 才能精确绑到"带 `List<Object> keys`" 的那个。
 *
 * @author buildcloud
 */
public class HotspotRateLimiterTest {

    private MaterialCacheProperties properties;

    @BeforeEach
    public void setUp() {
        properties = InMemoryRedisson.defaultProperties();
        properties.getHotspotRateLimit().setCount(3);
        properties.getHotspotRateLimit().setWindowSeconds(1);
    }

    // ========== 一、核心验收：超阈值 → 友好错误码 ==========

    @Test
    public void testExceedLimit_shouldThrowFriendlyErrorCode() {
        // 脚本替身：前 3 次返回 1/2/3（放行），第 4 次返回 -1（超限）——与真实 Lua 语义一致
        AtomicInteger counter = new AtomicInteger();
        HotspotRateLimiter limiter = limiterWithScript(keys -> {
            int current = counter.incrementAndGet();
            return current > 3 ? -1L : (long) current;
        });

        assertTrue(limiter.tryAcquire(100L), "窗口内第 1 次应放行");
        assertTrue(limiter.tryAcquire(100L), "窗口内第 2 次应放行");
        assertTrue(limiter.tryAcquire(100L), "窗口内第 3 次应放行");
        assertFalse(limiter.tryAcquire(100L), "第 4 次（超过阈值 3）应被限流");

        // **acquireOrThrow 抛业务错误码 1-102-100-000，而不是原始异常**
        ServiceException ex = assertThrows(ServiceException.class, () -> limiter.acquireOrThrow(100L),
                "超限时应抛 ServiceException");
        assertEquals(1_102_100_000, ex.getCode(), "错误码必须是 1-102-100-000（MATERIAL_RATE_LIMITED）");
        assertTrue(ex.getMessage().contains("100"), "提示语应带上物料编号，实际=" + ex.getMessage());
        assertTrue(ex.getMessage().contains("3"), "提示语应带上限流次数上限，实际=" + ex.getMessage());
        assertTrue(ex.getMessage().contains("该物料"), "提示语应是面向用户的友好文案，实际=" + ex.getMessage());
        System.out.printf("[限流] 前 3 次放行、第 4 次被拦：code=%d msg=%s%n", ex.getCode(), ex.getMessage());
    }

    @Test
    public void testWithinLimit_shouldPass() {
        HotspotRateLimiter limiter = limiterWithScript(keys -> 1L);
        assertTrue(limiter.tryAcquire(100L), "未超限应放行");
        limiter.acquireOrThrow(100L); // 不应抛错
    }

    @Test
    public void testDifferentMaterialIds_shouldUseDifferentKeys() {
        List<List<Object>> seenKeys = new CopyOnWriteArrayList<>();
        HotspotRateLimiter limiter = limiterWithScript(keys -> {
            seenKeys.add(keys);
            return 1L;
        });
        limiter.tryAcquire(1L);
        limiter.tryAcquire(2L);
        assertEquals(2, seenKeys.size(), "每次执行脚本都应记录一次 KEYS");
        assertEquals("rl:hotspot:material:1", seenKeys.get(0).get(0), "热点 key 应按 materialId 区分");
        assertEquals("rl:hotspot:material:2", seenKeys.get(1).get(0), "热点 key 应按 materialId 区分");
    }

    // ========== 二、降级与配置 ==========

    @Test
    public void testRedisFails_shouldDegradeToPass() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(any(StringCodec.class))).thenReturn(script);
        doAnswer(inv -> {
            throw new IllegalStateException("Redis 连接失败");
        }).when(script).eval(any(RScript.Mode.class), any(String.class), any(RScript.ReturnType.class),
                anyList(), any(), any());
        HotspotRateLimiter limiter = new HotspotRateLimiter();
        inject(limiter, "redissonClient", client);
        inject(limiter, "properties", properties);
        limiter.init();

        assertTrue(limiter.tryAcquire(100L), "Redis 异常时应**放行**（限流是保护层，不能成为可用性单点）");
    }

    @Test
    public void testInvalidConfig_shouldThrow() {
        properties.getHotspotRateLimit().setCount(0);
        HotspotRateLimiter limiter = limiterWithScript(keys -> 1L);
        assertThrows(IllegalStateException.class, () -> limiter.tryAcquire(100L),
                "count <= 0 属于配置错误，必须显式抛错（静默放行 = 限流悄悄失效）");
    }

    @Test
    public void testDisabled_shouldPassWithoutRedis() {
        properties.getHotspotRateLimit().setEnabled(false);
        // Redis 客户端**故意不注入**：总闸关闭时不应触碰 Redis（否则 Redis 挂了也会打 error 日志）
        HotspotRateLimiter limiter = new HotspotRateLimiter();
        inject(limiter, "properties", properties);
        assertTrue(limiter.tryAcquire(100L), "总闸关闭时应放行，且不访问 Redis");
    }

    @Test
    public void testNullMaterialId_shouldPass() {
        HotspotRateLimiter limiter = limiterWithScript(keys -> 1L);
        assertTrue(limiter.tryAcquire(null), "materialId 为 null 时不限流（交给参数校验）");
    }

    @Test
    public void testUnrecognizedReturnCode_shouldThrow() {
        HotspotRateLimiter limiter = limiterWithScript(keys -> -2L);
        assertThrows(IllegalStateException.class, () -> limiter.tryAcquire(100L),
                "脚本返回 -2（参数非法）时必须抛错，不能当成功也不能当限流");
    }

    @Test
    public void testNullReturnCode_shouldThrow() {
        HotspotRateLimiter limiter = limiterWithScript(keys -> null);
        assertThrows(IllegalStateException.class, () -> limiter.tryAcquire(100L),
                "脚本返回 null（脚本被清空/Redis 返回类型不符）必须抛错，不能静默放行");
    }

    // ========== 三、脚本副本一致性（与 W5-P1 的 StockLuaScriptSyncTest 同款纪律） ==========

    @Test
    public void testScriptContent_syncedWithRepoCopy() throws Exception {
        String classpathScript = readClasspath();
        Path root = Path.of(System.getProperty("user.dir"));
        while (root != null && !Files.exists(root.resolve("AGENTS.md"))) {
            root = root.getParent();
        }
        assertTrue(root != null, "未能定位仓库根（应以 AGENTS.md 为标志）");
        Path repoScript = root.resolve("scripts/lua/material-hotspot-ratelimit.lua");
        assertTrue(Files.exists(repoScript), "仓库脚本副本不存在：" + repoScript);
        String expected = Files.readString(repoScript, StandardCharsets.UTF_8);
        assertEquals(expected, classpathScript,
                "classpath 下的 Lua 脚本与 scripts/lua/ 副本必须逐字节一致（否则“文档里的脚本”与“真跑的脚本”会分叉）");
        System.out.printf("[脚本一致性] scripts/lua/material-hotspot-ratelimit.lua 与 classpath 副本一致（%d 字节）%n",
                classpathScript.getBytes(StandardCharsets.UTF_8).length);
    }

    // ========== 测试工具 ==========

    private String readClasspath() throws Exception {
        org.springframework.core.io.ClassPathResource resource =
                new org.springframework.core.io.ClassPathResource("lua/material-hotspot-ratelimit.lua");
        return new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /**
     * 用"返回码函数"构造 limiter（脚本替身）
     *
     * @param behavior 输入 KEYS（第一个元素是 key），输出脚本返回码
     * @return 装配好的 limiter
     */
    @SuppressWarnings("unchecked")
    private HotspotRateLimiter limiterWithScript(Function<List<Object>, Long> behavior) {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(any(StringCodec.class))).thenReturn(script);
        doAnswer(inv -> behavior.apply(inv.getArgument(3)))
                .when(script).eval(any(RScript.Mode.class), any(String.class), any(RScript.ReturnType.class),
                        anyList(), any(), any());
        HotspotRateLimiter limiter = new HotspotRateLimiter();
        inject(limiter, "redissonClient", client);
        inject(limiter, "properties", properties);
        limiter.init();
        return limiter;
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

}
