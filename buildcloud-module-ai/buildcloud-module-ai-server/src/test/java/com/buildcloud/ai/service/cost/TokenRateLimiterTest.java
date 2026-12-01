package com.buildcloud.ai.service.cost;

import com.buildcloud.ai.framework.config.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Token 限流单测（W7-P4）
 *
 * <p>用**内存假 Redis** 验证限流算法的逻辑（真实 Redis 行为由代码里的 Lua 保证，
 * 这里测的是「计数与判断」的正确性）。不花任何 token。</p>
 *
 * @author buildcloud
 */
public class TokenRateLimiterTest {

    private TokenRateLimiter limiter;
    private AiProperties props;

    @BeforeEach
    public void setUp() {
        props = new AiProperties();
        props.getRateLimit().setRequestsPerMinute(3);
        props.getRateLimit().setTokensPerMinute(1000);
        limiter = new TokenRateLimiter(new FakeStringRedisTemplate(), props);
    }

    @Test
    @DisplayName("请求数限制：超过 RPM 后被拒，异常信息可读")
    public void testRpmLimit() {
        // 前 3 次应通过
        for (int i = 1; i <= 3; i++) {
            assertDoesNotThrow(() -> limiter.acquireOrThrow(1L, 10),
                    "第 " + i + " 次应通过（RPM=3）");
        }
        // 第 4 次应被拒
        TokenRateLimiter.RateLimitExceededException ex = assertThrows(
                TokenRateLimiter.RateLimitExceededException.class,
                () -> limiter.acquireOrThrow(1L, 10),
                "超过 RPM 应被拒");
        assertEquals(TokenRateLimiter.RateLimitExceededException.Kind.RPM, ex.getKind());
        assertTrue(ex.getMessage().contains("过于频繁"), "异常信息应可读，实际：" + ex.getMessage());
    }

    @Test
    @DisplayName("用户隔离：一个用户超限不影响另一个用户")
    public void testUserIsolation() {
        for (int i = 1; i <= 3; i++) {
            limiter.acquireOrThrow(1L, 10);
        }
        // 用户 1 已超限
        assertThrows(TokenRateLimiter.RateLimitExceededException.class,
                () -> limiter.acquireOrThrow(1L, 10));
        // 用户 2 不受影响
        assertDoesNotThrow(() -> limiter.acquireOrThrow(2L, 10),
                "用户 2 不应受用户 1 的超限影响");
    }

    @Test
    @DisplayName("Token 量限制：单次超大请求被拒（防一次问巨长问题烧钱）")
    public void testTpmLimit() {
        // 单次 2000 token > TPM 1000 → 应被拒
        TokenRateLimiter.RateLimitExceededException ex = assertThrows(
                TokenRateLimiter.RateLimitExceededException.class,
                () -> limiter.acquireOrThrow(1L, 2000));
        assertEquals(TokenRateLimiter.RateLimitExceededException.Kind.TPM, ex.getKind());
        assertTrue(ex.getMessage().contains("token"), "异常信息应说明是 token 超限");
    }

    @Test
    @DisplayName("RPM 与 TPM 独立：只超 token 不超请求数时，报 TPM 而非 RPM")
    public void testRpmAndTpmIndependent() {
        // 第一次就带超大 token（RPM 还剩额度，TPM 直接超）
        TokenRateLimiter.RateLimitExceededException ex = assertThrows(
                TokenRateLimiter.RateLimitExceededException.class,
                () -> limiter.acquireOrThrow(1L, 5000));
        assertEquals(TokenRateLimiter.RateLimitExceededException.Kind.TPM,
                ex.getKind(), "应报 TPM（token 超限）而不是 RPM");
    }

    @Test
    @DisplayName("限流关闭（配置为 0）时不拦截")
    public void testDisabledWhenZero() {
        props.getRateLimit().setRequestsPerMinute(0);
        props.getRateLimit().setTokensPerMinute(0);
        // 连续调用 10 次都不应抛
        for (int i = 0; i < 10; i++) {
            assertDoesNotThrow(() -> limiter.acquireOrThrow(1L, 100000));
        }
    }

    @Test
    @DisplayName("null 用户归到 0（系统调用）")
    public void testNullUser() {
        assertDoesNotThrow(() -> limiter.acquireOrThrow(null, 10));
        assertDoesNotThrow(() -> limiter.acquireOrThrow(null, 10));
        assertDoesNotThrow(() -> limiter.acquireOrThrow(null, 10));
        assertThrows(TokenRateLimiter.RateLimitExceededException.class,
                () -> limiter.acquireOrThrow(null, 10),
                "null 用户应共享同一个计数桶");
    }

    /**
     * 内存版 StringRedisTemplate 替身：只实现 execute（Lua 脚本）的等价逻辑
     */
    static class FakeStringRedisTemplate extends org.springframework.data.redis.core.StringRedisTemplate {
        private final java.util.Map<String, AtomicLong> store = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(org.springframework.data.redis.core.script.RedisScript<T> script,
                             java.util.List<String> keys, Object... args) {
            String key = keys.get(0);
            long limit = Long.parseLong(String.valueOf(args[0]));
            long amount = Long.parseLong(String.valueOf(args[1]));
            AtomicLong counter = store.computeIfAbsent(key, k -> new AtomicLong(0));
            long current = counter.addAndGet(amount);
            // 模拟 Lua 的返回值：{1, current} 允许 / {0, current} 拒绝
            java.util.List<Long> result = new java.util.ArrayList<>();
            result.add(current > limit ? 0L : 1L);
            result.add(current);
            return (T) result;
        }
    }
}
