package com.buildcloud.ai.service.cost;

import com.buildcloud.ai.framework.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;

/**
 * Token 限流（按用户，Redis 固定窗口计数）
 *
 * <h3>为什么限流维度是「用户 × 每分钟」而不是「全局 QPS」</h3>
 * <p>LLM 的成本是**按用户摊**的。全局 QPS 限制挡不住「一个用户开十个窗口同时问」——
 * 那样他一个人吃掉所有额度，别人排队。所以必须**按用户**限。</p>
 *
 * <h3>为什么用固定窗口而不是滑动窗口/漏桶</h3>
 * <table>
 *   <tr><th>算法</th><th>实现复杂度</th><th>边界问题</th></tr>
 *   <tr><td>固定窗口（本实现）</td><td>低（INCR + EXPIRE）</td>
 *       <td>窗口交界处可能瞬时双倍（1 分钟内最多 2N 次）</td></tr>
 *   <tr><td>滑动窗口</td><td>中（ZSET 存时间戳）</td><td>无边界问题，但内存与 CPU 更高</td></tr>
 *   <tr><td>令牌桶/漏桶</td><td>中（Lua 脚本）</td><td>支持突发，但参数难调</td></tr>
 * </table>
 * <p><b>选固定窗口的理由</b>：本项目限流目的是「防止单用户刷爆预算」，不是「精确的流量整形」。
 * 窗口交界处翻倍（60 秒内最多 2×RPM 次）对预算影响可忽略，而实现简单意味着**不会出错**。
 * 这正是工程上的正确取舍——用复杂度换来的精度，在这里没有价值。</p>
 *
 * <h3>限的是什么：请求数 + Token 数双限</h3>
 * <ul>
 *   <li><b>请求数</b>（RPM）：防高频刷接口；</li>
 *   <li><b>Token 数</b>（TPM）：防单次超长上下文烧钱（一次塞 100k token 比刷 100 次更贵）；</li>
 * </ul>
 * <p>两者都要有——只限请求数挡不住「一次问巨长的问题」。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class TokenRateLimiter {

    private static final String KEY_RPM = "ai:rate:rpm:%d:%d";
    private static final String KEY_TPM = "ai:rate:tpm:%d:%d";

    /**
     * 原子化的「计数 + 超限判断 + 设置过期」
     *
     * <p>为什么用 Lua：如果先 INCR 再单独 EXPIRE，两次命令之间进程崩溃会导致 key 永不过期
     * （用户被永久封禁）。Lua 脚本在 Redis 内原子执行，避免这个竞态。</p>
     */
    private static final String LUA_COUNT = String.join("\n",
            "local key = KEYS[1]",
            "local limit = tonumber(ARGV[1])",
            "local amount = tonumber(ARGV[2])",
            "local window = tonumber(ARGV[3])",
            "local current = redis.call('INCRBY', key, amount)",
            // 第一次创建时设过期（窗口长度）
            "if current == amount then",
            "  redis.call('EXPIRE', key, window)",
            "end",
            "if current > limit then",
            "  return {0, current}",
            "end",
            "return {1, current}");

    private final StringRedisTemplate redisTemplate;
    private final AiProperties aiProperties;
    private final DefaultRedisScript<java.util.List> countScript;

    public TokenRateLimiter(StringRedisTemplate redisTemplate, AiProperties aiProperties) {
        this.redisTemplate = redisTemplate;
        this.aiProperties = aiProperties;
        this.countScript = new DefaultRedisScript<>(LUA_COUNT, java.util.List.class);
    }

    /**
     * 调用前检查并预占额度
     *
     * @param userId       用户编号
     * @param estimatedTokens 本次预估消耗的 token（用于 TPM 检查）
     * @throws RateLimitExceededException 超限时抛出（带用户可读信息）
     */
    public void acquireOrThrow(Long userId, int estimatedTokens) {
        long uid = userId == null ? 0L : userId;
        long windowSecond = currentWindowKey();

        // ---------- ① 请求数限制（RPM） ----------
        int rpm = aiProperties.getRateLimit().getRequestsPerMinute() == null
                ? 20 : aiProperties.getRateLimit().getRequestsPerMinute();
        if (rpm > 0) {
            String key = String.format(KEY_RPM, uid, windowSecond);
            java.util.List<?> result = redisTemplate.execute(countScript,
                    Collections.singletonList(key), String.valueOf(rpm), "1", "60");
            boolean allowed = result != null && !result.isEmpty()
                    && String.valueOf(result.get(0)).equals("1");
            if (!allowed) {
                long current = result != null && result.size() > 1
                        ? Long.parseLong(String.valueOf(result.get(1))) : -1;
                log.warn("[acquireOrThrow][请求数超限] userId={} used={} limit={}/min", uid, current, rpm);
                throw new RateLimitExceededException(
                        String.format("请求过于频繁（每分钟最多 %d 次），请稍后再试。", rpm),
                        RateLimitExceededException.Kind.RPM);
            }
        }

        // ---------- ② Token 数限制（TPM，预估） ----------
        int tpm = aiProperties.getRateLimit().getTokensPerMinute() == null
                ? 40000 : aiProperties.getRateLimit().getTokensPerMinute();
        if (tpm > 0 && estimatedTokens > 0) {
            String key = String.format(KEY_TPM, uid, windowSecond);
            java.util.List<?> result = redisTemplate.execute(countScript,
                    Collections.singletonList(key), String.valueOf(tpm),
                    String.valueOf(estimatedTokens), "60");
            boolean allowed = result != null && !result.isEmpty()
                    && String.valueOf(result.get(0)).equals("1");
            if (!allowed) {
                long current = result != null && result.size() > 1
                        ? Long.parseLong(String.valueOf(result.get(1))) : -1;
                log.warn("[acquireOrThrow][token 超限] userId={} used={} limit={}/min estimated={}",
                        uid, current, tpm, estimatedTokens);
                throw new RateLimitExceededException(
                        String.format("本分钟 token 用量已达上限（%d），请稍后再试或简化问题。", tpm),
                        RateLimitExceededException.Kind.TPM);
            }
        }
    }

    /**
     * 当前分钟的时间戳（作为窗口 key 的一部分）
     *
     * <p>用「分钟数」而非「秒数」：窗口是 1 分钟，同一分钟内的请求共享同一个 key。
     * 换分钟就换 key，旧的 key 由 TTL 自动清理。</p>
     */
    private long currentWindowKey() {
        return System.currentTimeMillis() / 60_000L;
    }

    /**
     * 限流超限异常
     */
    public static class RateLimitExceededException extends RuntimeException {
        private final Kind kind;

        public RateLimitExceededException(String message, Kind kind) {
            super(message);
            this.kind = kind;
        }

        public Kind getKind() {
            return kind;
        }

        /** 超限类型（便于上层区分：请求频率 vs token 量） */
        public enum Kind {
            RPM,
            TPM
        }
    }
}
