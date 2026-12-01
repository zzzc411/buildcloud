package com.buildcloud.ai.service.cost;

import com.buildcloud.ai.framework.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Token 用量统计与预算熔断（W7-P4，spec §5.5 D19）
 *
 * <h3>为什么必须有这一层</h3>
 * <p>LLM 调用是**唯一按量计费**的外部依赖。没有用量追踪的系统会出现两种事故：</p>
 * <ol>
 *   <li><b>预算超支</b>：某个用户/某个 bug 疯狂调用，月底账单爆炸；</li>
 *   <li><b>成本不可归因</b>：不知道钱花在哪个用户、哪个模型、哪个功能上，无法优化。</li>
 * </ol>
 *
 * <h3>统计维度（三层）</h3>
 * <table>
 *   <tr><th>层级</th><th>Key</th><th>用途</th></tr>
 *   <tr><td>用户维度</td><td>{@code ai:usage:user:{userId}:{yyyyMMdd}}</td><td>限流依据、异常用户识别</td></tr>
 *   <tr><td>全局维度</td><td>{@code ai:usage:total:{yyyyMMdd}}</td><td>预算熔断依据</td></tr>
 *   <tr><td>模型维度</td><td>{@code ai:usage:model:{model}:{yyyyMMdd}}</td><td>多供应商成本对比（换模型决策依据）</td></tr>
 * </table>
 *
 * <h3>为什么用 Redis 而不是数据库</h3>
 * <p>每个 LLM 请求都要读写用量（高频）。写 MySQL 会给业务库增加大量小事务；
 * Redis 的 {@code INCR} 是原子的，且天然支持 TTL（按天过期）。
 * **持久化到 {@code bc_ai_chat_message} 的 token 字段**作为对账依据，Redis 只是实时计数器。</p>
 *
 * <h3>熔断策略：渐进式，不是一刀切</h3>
 * <pre>
 *   用量 < 80% 预算  → 正常运行
 *   80% ≤ 用量 < 100% → 正常运行 + **告警日志**（给运维反应时间）
 *   用量 ≥ 100%      → **拒绝调用**，返回明确错误
 * </pre>
 * <p>为什么 80% 就告警而不是等到 100%：让人有时间决定「加预算」还是「限流」，
 * 而不是等系统突然停摆。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class TokenUsageService {

    private static final String KEY_USER = "ai:usage:user:%d:%s";
    private static final String KEY_TOTAL = "ai:usage:total:%s";
    private static final String KEY_MODEL = "ai:usage:model:%s:%s";

    /** Redis key 保留 40 天（够查一个月的历史对比） */
    private static final Duration KEY_TTL = Duration.ofDays(40);

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final StringRedisTemplate redisTemplate;
    private final AiProperties aiProperties;

    /** 当日是否已告警过（避免每次调用都打日志刷屏） */
    private volatile String alertedDay = null;

    public TokenUsageService(StringRedisTemplate redisTemplate, AiProperties aiProperties) {
        this.redisTemplate = redisTemplate;
        this.aiProperties = aiProperties;
    }

    /**
     * 记录一次调用的 token 用量
     *
     * @param userId           用户编号（null 表示系统调用，归到 0）
     * @param model            模型名
     * @param promptTokens     提示词 token
     * @param completionTokens 生成 token
     */
    public void record(Long userId, String model, int promptTokens, int completionTokens) {
        int total = promptTokens + completionTokens;
        if (total <= 0) {
            return;
        }
        String day = LocalDate.now().format(DAY_FMT);
        try {
            String userKey = String.format(KEY_USER, userId == null ? 0L : userId, day);
            String totalKey = String.format(KEY_TOTAL, day);
            String modelKey = String.format(KEY_MODEL, model == null ? "unknown" : model, day);

            Long userAfter = redisTemplate.opsForValue().increment(userKey, total);
            Long totalAfter = redisTemplate.opsForValue().increment(totalKey, total);
            redisTemplate.opsForValue().increment(modelKey, total);

            // 首次创建时设 TTL（每次都设也无害，但会重置过期时间，所以用 if 判断）
            if (userAfter != null && userAfter == total) {
                redisTemplate.expire(userKey, KEY_TTL);
            }
            if (totalAfter != null && totalAfter == total) {
                redisTemplate.expire(totalKey, KEY_TTL);
                redisTemplate.expire(modelKey, KEY_TTL);
            }

            // 预算告警（每天只打一次，避免刷屏）
            if (totalAfter != null) {
                checkBudgetAlert(totalAfter, day);
            }
        } catch (Exception e) {
            // 统计失败不应影响主流程：LLM 已经调完了，token 已经花了，
            // 这里抛异常只会让用户看到错误却没有结果，损失更大
            log.error("[record][用量统计失败（不影响主流程） userId={} model={} tokens={}]",
                    userId, model, total, e);
        }
    }

    /**
     * 检查预算并决定是否允许调用
     *
     * @param userId 用户编号
     * @throws IllegalStateException 预算耗尽时抛出（阻止调用）
     */
    public void checkBudgetBeforeCall(Long userId) {
        double budget = aiProperties.getCost().getBudgetCny() == null
                ? 50.0 : aiProperties.getCost().getBudgetCny();
        if (budget <= 0) {
            // 预算 <= 0 视为不限制（本地开发常见）
            return;
        }
        String day = LocalDate.now().format(DAY_FMT);
        String totalKey = String.format(KEY_TOTAL, day);
        try {
            String value = redisTemplate.opsForValue().get(totalKey);
            long usedTokens = value == null ? 0 : Long.parseLong(value);
            double usedCost = estimateCost(usedTokens);

            if (usedCost >= budget) {
                String msg = String.format(
                        "AI 预算已耗尽（今日累计 %.4f 元 / 预算 %.2f 元，%d token）。"
                                + "请联系管理员调整 buildcloud.ai.cost.budget-cny，或次日自动恢复。",
                        usedCost, budget, usedTokens);
                log.error("[checkBudget][预算熔断] userId={} {}", userId, msg);
                throw new IllegalStateException(msg);
            }

            double ratio = usedCost / budget;
            double alertRatio = aiProperties.getCost().getAlertRatio() == null
                    ? 0.8 : aiProperties.getCost().getAlertRatio();
            if (ratio >= alertRatio && !day.equals(alertedDay)) {
                alertedDay = day;
                log.warn("[checkBudget][预算即将耗尽] 已用 {:.2f}%（{}/{} 元，{} token），"
                                + "请关注后续用量或调整预算上限",
                        ratio * 100, String.format("%.4f", usedCost), String.format("%.2f", budget), usedTokens);
            }
        } catch (IllegalStateException e) {
            throw e;   // 熔断异常要往外抛
        } catch (Exception e) {
            // Redis 读失败时**放行**：宁可少拦一次，也不能因为统计系统故障让整个问答不可用
            log.error("[checkBudget][用量查询失败，本次放行 userId={}]", userId, e);
        }
    }

    /**
     * 查用户当日用量
     */
    public long getUserDailyTokens(Long userId) {
        String day = LocalDate.now().format(DAY_FMT);
        String value = redisTemplate.opsForValue().get(String.format(KEY_USER, userId == null ? 0L : userId, day));
        return value == null ? 0 : Long.parseLong(value);
    }

    /**
     * 查全局当日用量
     */
    public long getTotalDailyTokens() {
        String day = LocalDate.now().format(DAY_FMT);
        String value = redisTemplate.opsForValue().get(String.format(KEY_TOTAL, day));
        return value == null ? 0 : Long.parseLong(value);
    }

    /**
     * 预算使用情况快照（看板用）
     */
    public BudgetSnapshot snapshot() {
        long tokens = getTotalDailyTokens();
        double budget = aiProperties.getCost().getBudgetCny() == null ? 50.0 : aiProperties.getCost().getBudgetCny();
        double used = estimateCost(tokens);
        BudgetSnapshot snap = new BudgetSnapshot();
        snap.setDailyTokens(tokens);
        snap.setEstimatedCostCny(round4(used));
        snap.setBudgetCny(budget);
        snap.setUsedRatio(budget <= 0 ? 0 : round4(used / budget));
        snap.setRemainingCny(round4(Math.max(0, budget - used)));
        return snap;
    }

    /**
     * 估算成本（元）
     *
     * <p>为什么用一个混合单价：一次问答里 embedding 的 token 远少于 chat，
     * 但两者单价不同。精确做法是分别统计，这里为简化用一个加权单价
     * （按典型比例 1:10 混合）。**真实成本以账单为准**，这里是熔断依据不是财务报表。</p>
     */
    private double estimateCost(long tokens) {
        double chatPrice = aiProperties.getCost().getChatPricePer1k() == null
                ? 0.001 : aiProperties.getCost().getChatPricePer1k();
        double embeddingPrice = aiProperties.getCost().getEmbeddingPricePer1k() == null
                ? 0.000125 : aiProperties.getCost().getEmbeddingPricePer1k();
        // 典型比例：embedding 占 1/11，chat 占 10/11
        double blended = (chatPrice * 10 + embeddingPrice) / 11;
        return tokens * blended / 1000.0;
    }

    private void checkBudgetAlert(Long totalAfter, String day) {
        double budget = aiProperties.getCost().getBudgetCny() == null
                ? 50.0 : aiProperties.getCost().getBudgetCny();
        if (budget <= 0) {
            return;
        }
        double ratio = estimateCost(totalAfter) / budget;
        double alertRatio = aiProperties.getCost().getAlertRatio() == null
                ? 0.8 : aiProperties.getCost().getAlertRatio();
        if (ratio >= alertRatio && !day.equals(alertedDay)) {
            alertedDay = day;
            log.warn("[budget][预算告警] 今日已用 {}% （{} token），超过告警线 {}%",
                    String.format("%.1f", ratio * 100), totalAfter,
                    String.format("%.0f", alertRatio * 100));
        }
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * 预算快照
     */
    @lombok.Data
    public static class BudgetSnapshot {
        private long dailyTokens;
        private double estimatedCostCny;
        private double budgetCny;
        /** 已用比例（0~1+） */
        private double usedRatio;
        private double remainingCny;
    }
}
