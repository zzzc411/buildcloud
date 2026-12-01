package com.buildcloud.ai.service.cost;

import com.buildcloud.ai.framework.config.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Token 用量统计与预算熔断单测（W7-P4）
 *
 * <h3>为什么这个逻辑值得认真测</h3>
 * <p>它是**成本控制的最后一道闸**。判错的两种后果：</p>
 * <ul>
 *   <li><b>太松</b>：预算早用完了还在放行 → 账单超支（真金白银）；</li>
 *   <li><b>太严</b>：明明还有额度却拒绝服务 → 用户投诉，业务不可用。</li>
 * </ul>
 * <p>而且它涉及**累加**（多用户、多模型），累加错位比判断错更隐蔽。所以这里既测阈值判断，
 * 也测累加口径。</p>
 *
 * <h3>为什么用 Mockito 而不是手写 Redis 替身</h3>
 * <p>{@code ValueOperations} 接口有几十个方法，手写实现既冗长又容易漏（编译报"必须覆盖"）。
 * Mockito 的 {@code doAnswer} 可以只实现用到的那几个方法，且 INCR 语义一目了然。
 * 这也符合 AGENTS §6.3「不臆造 API」——用成熟的测试工具，而不是自己拼。</p>
 *
 * @author buildcloud
 */
public class TokenUsageServiceTest {

    private TokenUsageService service;
    private Map<String, AtomicLong> store;
    private AiProperties props;

    @BeforeEach
    @SuppressWarnings("unchecked")
    public void setUp() {
        store = new ConcurrentHashMap<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);

        // 模拟 INCR：返回累加后的值（Redis 的真实语义）
        when(valueOps.increment(anyString(), anyLong()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(0);
                    long delta = inv.getArgument(1);
                    return store.computeIfAbsent(key, k -> new AtomicLong(0)).addAndGet(delta);
                });
        // 模拟 GET
        when(valueOps.get(anyString()))
                .thenAnswer(inv -> {
                    AtomicLong v = store.get(inv.getArgument(0));
                    return v == null ? null : String.valueOf(v.get());
                });
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.expire(anyString(), any(java.time.Duration.class))).thenReturn(true);

        props = new AiProperties();
        props.getCost().setBudgetCny(0.01);
        props.getCost().setAlertRatio(0.8);
        props.getCost().setChatPricePer1k(0.001);
        props.getCost().setEmbeddingPricePer1k(0.000125);
        service = new TokenUsageService(redis, props);
    }

    @Test
    @DisplayName("累加正确：多次记录后总量等于各次之和")
    public void testAccumulate() {
        service.record(1L, "qwen-flash", 100, 50);
        service.record(1L, "qwen-flash", 200, 100);
        service.record(2L, "qwen-flash", 50, 25);

        assertEquals(450, service.getUserDailyTokens(1L), "用户 1 累加应正确（150+300）");
        assertEquals(75, service.getUserDailyTokens(2L), "用户 2 独立计数");
        assertEquals(525, service.getTotalDailyTokens(), "全局累加应正确（450+75）");
    }

    @Test
    @DisplayName("零/负 token 不计数（防御异常调用）")
    public void testZeroTokensIgnored() {
        service.record(1L, "qwen-flash", 0, 0);
        service.record(1L, "qwen-flash", -10, 5);
        assertEquals(0, service.getTotalDailyTokens(), "零或负 token 不应计入");
    }

    @Test
    @DisplayName("预算充足时不熔断")
    public void testBudgetSufficient() {
        props.getCost().setBudgetCny(50.0);
        service.record(1L, "qwen-flash", 100, 100);
        assertDoesNotThrow(() -> service.checkBudgetBeforeCall(1L), "预算充足时不应熔断");
    }

    @Test
    @DisplayName("<b>预算耗尽时熔断</b>：拒绝调用并给出可读提示")
    public void testBudgetExhausted() {
        // 预算 0.01 元；混合单价约 0.00092 元/千 token → 约 11k token 用完
        props.getCost().setBudgetCny(0.01);
        service.record(1L, "qwen-flash", 15000, 5000);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.checkBudgetBeforeCall(1L), "预算耗尽应熔断");
        assertTrue(ex.getMessage().contains("预算"), "提示应说明预算问题，实际：" + ex.getMessage());
    }

    @Test
    @DisplayName("预算 <= 0 视为不限制（本地开发常用）")
    public void testBudgetDisabled() {
        props.getCost().setBudgetCny(0.0);
        service.record(1L, "qwen-flash", 999999, 999999);
        assertDoesNotThrow(() -> service.checkBudgetBeforeCall(1L), "预算设为 0 应表示不限制");
    }

    @Test
    @DisplayName("快照：返回正确的用量比例与剩余额度")
    public void testSnapshot() {
        props.getCost().setBudgetCny(1.0);
        service.record(1L, "qwen-flash", 500000, 100000);

        TokenUsageService.BudgetSnapshot snap = service.snapshot();
        assertEquals(600000, snap.getDailyTokens());
        assertEquals(1.0, snap.getBudgetCny(), 0.001);
        assertTrue(snap.getEstimatedCostCny() > 0, "应估算出非零成本");
        assertTrue(snap.getUsedRatio() > 0, "使用比例应大于 0");
        assertTrue(snap.getRemainingCny() >= 0, "剩余额度不应为负");
        assertEquals(1.0, snap.getEstimatedCostCny() + snap.getRemainingCny(), 0.01,
                "成本 + 剩余应约等于预算");
    }

    @Test
    @DisplayName("Redis 故障时不阻断主流程（统计失败不应让用户看不到答案）")
    @SuppressWarnings("unchecked")
    public void testRedisFailureDoesNotBreakCall() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.opsForValue()).thenThrow(new RuntimeException("Redis 连接失败（模拟）"));
        TokenUsageService brokenService = new TokenUsageService(brokenRedis, props);

        assertDoesNotThrow(() -> brokenService.record(1L, "qwen-flash", 100, 100),
                "统计失败不应影响主流程");
        assertDoesNotThrow(() -> brokenService.checkBudgetBeforeCall(1L),
                "统计系统故障时应放行，而不是拒绝服务");
    }

    @Test
    @DisplayName("多模型分别计数（换模型对比成本的依据）")
    public void testMultiModelTracking() {
        service.record(1L, "qwen-flash", 100, 0);
        service.record(1L, "qwen-plus", 200, 0);

        assertEquals(300, service.getTotalDailyTokens());
        assertTrue(store.keySet().stream().anyMatch(k -> k.contains("qwen-flash")),
                "应有 qwen-flash 的独立计数");
        assertTrue(store.keySet().stream().anyMatch(k -> k.contains("qwen-plus")),
                "应有 qwen-plus 的独立计数");
    }
}