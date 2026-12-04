package com.buildcloud.material.framework.sentinel;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.context.ContextUtil;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 熔断状态机单测：OPEN → 熔断期请求不打业务 → timeWindow 后 HALF_OPEN 放行恢复
 * （plan-sp-resilience Phase 2 验收标准：故障注入触发 → 熔断期不打下游 → 自动半开恢复）
 *
 * ========== 测试策略（不引业务类，直接压 Sentinel 核心） ==========
 *
 * 用 Sentinel 原生 API（{@code SphU.entry} + {@code Tracer.trace}）在测试资源上
 * 注入"故障"（抛异常计满）：业务方法是否被跳过用**计数器**证明——
 * 熔断打开后的 {@code SphU.entry} 抛 {@code BlockException}，业务代码（计数器 +1）
 * 根本不执行。这与 {@code @SentinelResource} 的 AOP 行为同构（切面内部就是
 * SphU.entry + 业务 ProceedingJoinPoint.proceed），且不依赖 Spring 容器/AOP 代理，
 * 在纯单测里可复现完整状态机。
 *
 * 为什么不用 @SpringBootTest：熔断状态机是 Sentinel 核心行为，与 DB/Redis 无关；
 * H2 + Mockito 在这里只会拖慢测试，验证不了任何 Sentinel 特有语义。
 *
 * ========== 状态隔离（每个用例独立资源名） ==========
 *
 * Sentinel 的 DegradeRuleManager / ClusterNode 是**进程级全局**状态：
 * 每个用例用独立的资源名（{@code test-case-N-...}）避免用例间互串，
 * 且 @AfterEach 清掉本用例注册的规则（不留全局残留影响其他测试类）。
 *
 * @author buildcloud
 */
public class MaterialSentinelDegradeTest {

    /**
     * 本用例注册过的资源名（@AfterEach 清规则）
     */
    private final List<String> registeredResources = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    public void cleanRules() {
        for (String resource : registeredResources) {
            DegradeRuleManager.loadRules(new ArrayList<>(DegradeRuleManager.getRules().stream()
                    .filter(r -> !r.getResource().equals(resource))
                    .toList()));
        }
        ContextUtil.exit();
    }

    /**
     * 注册一条异常比例熔断规则并返回（阈值取测试专用小值：5 个请求、比例 0.5、熔断 1s——
     * 生产阈值见 MaterialSentinelConfig，测试用小值是为了"熔断时长可控、单测跑得快"）
     */
    private DegradeRule registerExceptionRatioRule(String resource, int minRequestAmount,
                                                   double ratio, int timeWindowSec) {
        DegradeRule rule = MaterialSentinelConfig.degradeRule(resource,
                RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO, ratio, 0.5,
                minRequestAmount, 60000, timeWindowSec);
        DegradeRuleManager.loadRules(new ArrayList<>(mergeRule(resource, rule)));
        registeredResources.add(resource);
        return rule;
    }

    private List<DegradeRule> mergeRule(String resource, DegradeRule newRule) {
        List<DegradeRule> merged = new ArrayList<>(DegradeRuleManager.getRules().stream()
                .filter(r -> !r.getResource().equals(resource))
                .toList());
        merged.add(newRule);
        return merged;
    }

    /**
     * 模拟一次"业务调用"：entry 成功 → 计数器 +1（模拟业务执行）→ 抛异常并 trace（故障注入）
     *
     * @return true = 业务被执行；false = 被熔断（BlockException，业务未执行）
     */
    private boolean invokeBusiness(String resource, AtomicInteger businessCounter, boolean fail) {
        ContextUtil.enter("test-context");
        try (Entry entry = SphU.entry(resource, EntryType.OUT)) {
            businessCounter.incrementAndGet(); // ← 业务方法体：熔断打开时这行不执行
            if (fail) {
                RuntimeException bizError = new IllegalStateException("注入的下游故障");
                Tracer.trace(bizError); // 计入异常统计（与 @SentinelResource 切面行为一致）
                throw bizError;
            }
            return true;
        } catch (BlockException e) {
            return false; // 熔断触发：业务根本没执行
        } catch (IllegalStateException injected) {
            // 故障注入的异常被"调用方"（真实链路里是 Controller 层/全局异常处理器）接住：
            // 业务确实执行了，只是失败了（异常已由 Tracer.trace 计入熔断统计）
            return true;
        } finally {
            ContextUtil.exit();
        }
    }

    // ========== 一、验收：熔断触发 → 熔断期请求不打业务 → 半开恢复 ==========

    @Test
    public void testCircuitBreaker_triggerOpenHalfOpenRecover() throws InterruptedException {
        String resource = "test-cb-" + System.nanoTime();
        // minRequestAmount=6, ratio=0.5：6 次异常即可触发（快速、可控）
        registerExceptionRatioRule(resource, 6, 0.5, 1);

        AtomicInteger businessCounter = new AtomicInteger();
        // 阶段 1：连续 6 次"下游故障"（异常比例 100% > 50%）
        for (int i = 0; i < 6; i++) {
            assertTrue(invokeBusiness(resource, businessCounter, true),
                    "第 " + (i + 1) + " 次故障请求应放行进业务（还未熔断）");
        }
        assertEquals(6, businessCounter.get(), "熔断前业务被执行 6 次");

        // 阶段 2：第 7 次应直接被熔断（OPEN）——业务计数器不再增长 = "请求不打到下游"
        assertFalse(invokeBusiness(resource, businessCounter, false),
                "熔断打开后应直接 BlockException，业务不执行");
        assertFalse(invokeBusiness(resource, businessCounter, false),
                "熔断期第 2 次也应被拦");
        assertEquals(6, businessCounter.get(),
                "熔断期业务计数器不变 = 熔断期间请求不打到下游（验收标准②）");

        // 阶段 3：等过 timeWindow(1s) → HALF_OPEN：放一个探测请求进业务（半开放行）
        Thread.sleep(1100);
        assertTrue(invokeBusiness(resource, businessCounter, false),
                "timeWindow 之后半开探测请求应放行进业务（恢复）");
        assertEquals(7, businessCounter.get(), "半开放行后业务计数器 +1");
        // 半开探测成功 → 回到 CLOSED：后续请求正常放行
        assertTrue(invokeBusiness(resource, businessCounter, false),
                "半开成功后应恢复 CLOSED，后续请求正常");
        System.out.printf("[熔断状态机] %s：6 次故障 → OPEN 拦截 → 1.1s 后 HALF_OPEN 放行 → 恢复 CLOSED%n", resource);
    }

    // ========== 二、开关关闭时行为等价不限流 ==========

    @Test
    public void testDisabled_noRulesRegistered_andDirectPass() {
        // 结构性验证：@ConditionalOnProperty(matchIfMissing=true, havingValue="true")——
        // enabled=false 时 MaterialSentinelConfig 整个不装配（无 bean → 无 @PostConstruct →
        // 无 registerLocalDefaultRules → 无 NacosDataSource）。这里验证等效行为：
        // 规则不存在时资源直通（这正是"关闭时资源不注册"的运行期等价效果）。
        String resource = "test-disabled-" + System.nanoTime();
        // 故意不注册任何规则
        AtomicInteger businessCounter = new AtomicInteger();
        for (int i = 0; i < 20; i++) {
            assertTrue(invokeBusiness(resource, businessCounter, false),
                    "无规则（=开关关闭未注册资源保护）时应全部直通");
        }
        assertEquals(20, businessCounter.get(), "所有请求都进了业务（不限流不熔断）");
        // 另外验证注解解析路径的开关语义：SentinelProperty 默认值见 MaterialSentinelConfig
        // 的 @ConditionalOnProperty——用反射断言注解存在且 matchIfMissing=true（默认开）
        org.springframework.boot.autoconfigure.condition.ConditionalOnProperty conditional =
                MaterialSentinelConfig.class.getAnnotation(
                        org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertTrue(conditional != null && conditional.matchIfMissing(),
                "buildcloud.sentinel.enabled 未配置时应默认开启（matchIfMissing=true）");
        assertEquals("false".equals("") ? null : "true", conditional.havingValue(),
                "havingValue 必须 = true");
    }

    // ========== 三、慢调用比例规则也能熔断（第二套策略的等价验证） ==========

    @Test
    public void testSlowCallRatio_circuitBreakerOpens() throws InterruptedException {
        String resource = "test-slow-" + System.nanoTime();
        // 慢调用规则：RT>20ms 记慢（测试专用小阈值；生产 500ms 见配置类注释），比例 0.5
        DegradeRule rule = MaterialSentinelConfig.degradeRule(resource,
                RuleConstant.DEGRADE_GRADE_RT, 20.0, 0.5, 6, 60000, 1);
        DegradeRuleManager.loadRules(new ArrayList<>(mergeRule(resource, rule)));
        registeredResources.add(resource);

        AtomicInteger businessCounter = new AtomicInteger();
        ContextUtil.enter("test-context");
        // 6 次慢调用（业务执行耗时 30ms > 20ms 阈值；RT 由 Sentinel 在 entry.exit 时实测——
        // StatisticSlot 记录的是从 entry 到 exit 的真实耗时，sleep 30ms 即被计为慢调用）
        for (int i = 0; i < 6; i++) {
            try (Entry entry = SphU.entry(resource, EntryType.OUT)) {
                businessCounter.incrementAndGet();
                Thread.sleep(30); // 注入"慢"
            } catch (BlockException e) {
                throw new IllegalStateException("前 6 次不应被熔断", e);
            }
        }
        assertEquals(6, businessCounter.get());
        // 第 7 次：熔断应已打开
        try (Entry entry = SphU.entry(resource, EntryType.OUT)) {
            businessCounter.incrementAndGet();
            throw new IllegalStateException("慢调用熔断应已打开，不应走到这里");
        } catch (BlockException expected) {
            // 熔断期：业务未执行
        }
        assertEquals(6, businessCounter.get(), "慢调用熔断打开后请求不打到业务");
        ContextUtil.exit();
        System.out.printf("[慢调用熔断] %s：6 次慢调用 → OPEN%n", resource);
    }
}
