package com.buildcloud.ai.service.chat;

import com.buildcloud.ai.framework.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 对话模型故障切换（主备切换 + 自动恢复）
 *
 * <h3>为什么需要这一层</h3>
 * <p>LLM 服务商会挂。DeepSeek 历史上出现过多次大规模不可用（几小时级）。
 * 如果系统只有一个供应商，对方挂了 = 我们的 AI 功能全挂。对企业应用这是不可接受的——
 * 「知识库助手暂时不好用」和「完全不能用」是两种性质的问题。</p>
 *
 * <h3>切换策略：基于连续失败计数，而非单次失败</h3>
 * <pre>
 *   主供应商连续失败 N 次（默认 3） → 切到备供应商
 *   切换到备后，每隔 T 秒（默认 60）用主供应商试一次：
 *     成功 → 切回主（主已恢复）
 *     失败 → 继续用备，重置计时器
 * </pre>
 *
 * <h3>为什么是「连续失败 N 次」而不是「失败一次就切」</h3>
 * <p>单次失败可能是网络抖动、限流（429）、偶发超时。如果一失败就切，
 * 会出现「在主备之间反复横跳」的抖动（flapping），比不切还糟。
 * 连续 3 次失败才认为是供应商级别的故障。</p>
 *
 * <h3>为什么不直接用 Spring Cloud CircuitBreaker / Resilience4j</h3>
 * <p>那套是通用的熔断降级框架（熔断、半开、隔离仓），能力远超本场景需要。
 * 这里只有「两个供应商、主备切换」一个诉求，用状态机 + 计数器 30 行代码就够，
 * 且**行为完全可预测**（面试能讲清楚每一步）。引入框架是为了通用性付复杂度，
 * 本项目不需要。这个取舍同 {@code design-concurrent} 里「不用 Sentinel」的思路一致。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class ChatServiceFailover {

    private final AiProperties.Chat properties;
    private final ObjectProvider<ChatService> chatServiceProvider;

    /** 主供应商连续失败次数 */
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    /** 当前是否在用备供应商 */
    private volatile boolean usingFallback = false;

    /** 上次尝试探测主供应商的时间（毫秒） */
    private final AtomicLong lastPrimaryProbeAt = new AtomicLong(0);

    public ChatServiceFailover(AiProperties aiProperties,
                               ObjectProvider<ChatService> chatServiceProvider) {
        this.properties = aiProperties.getChat();
        this.chatServiceProvider = chatServiceProvider;
    }

    /**
     * 执行一次对话调用（自动处理主备切换）
     *
     * @param invoker 实际调用逻辑（传入 ChatService 执行）
     * @param <T>     返回类型
     * @return 调用结果
     */
    public <T> T execute(ChatInvoker<T> invoker) {
        ChatService primary = chatServiceProvider.getIfAvailable();
        if (primary == null) {
            throw new IllegalStateException("没有可用的 ChatService（检查 buildcloud.ai.chat.provider 配置）");
        }

        AiProperties.Fallback fallbackCfg = properties.getFallback();

        // ---------- 判断当前该用谁 ----------
        if (usingFallback && Boolean.TRUE.equals(fallbackCfg.getEnabled())) {
            // 已切到备：每隔 recoveryCheckSeconds 探测一次主是否恢复
            long now = System.currentTimeMillis();
            long intervalMs = (fallbackCfg.getRecoveryCheckSeconds() == null ? 60
                    : fallbackCfg.getRecoveryCheckSeconds()) * 1000L;
            if (now - lastPrimaryProbeAt.get() >= intervalMs) {
                lastPrimaryProbeAt.set(now);
                try {
                    // 探测：用主供应商真实调一次（这里用 invoker 执行极小请求）
                    T result = invoker.invoke(primary);
                    log.info("[failover][主供应商已恢复，切回] model={}", primary.modelName());
                    usingFallback = false;
                    consecutiveFailures.set(0);
                    return result;
                } catch (Exception e) {
                    log.warn("[failover][主供应商仍未恢复，继续使用备供应商] reason={}", e.getMessage());
                    // 继续走备
                }
            }
            // 用备供应商（当前实现由 provider 配置决定，见类注释的局限说明）
            return invokeWithFallback(invoker);
        }

        // ---------- 尝试主供应商 ----------
        try {
            T result = invoker.invoke(primary);
            // 成功：清零失败计数
            if (consecutiveFailures.get() > 0) {
                log.info("[failover][主供应商恢复正常，失败计数清零]");
                consecutiveFailures.set(0);
            }
            return result;
        } catch (Exception e) {
            int failures = consecutiveFailures.incrementAndGet();
            int threshold = fallbackCfg.getFailureThreshold() == null ? 3 : fallbackCfg.getFailureThreshold();
            log.warn("[failover][主供应商调用失败 {}/{}] model={} reason={}",
                    failures, threshold, primary.modelName(), e.getMessage());

            boolean fallbackEnabled = Boolean.TRUE.equals(fallbackCfg.getEnabled());
            if (failures >= threshold && fallbackEnabled) {
                log.error("[failover][连续失败达阈值，切换到备供应商]");
                usingFallback = true;
                lastPrimaryProbeAt.set(System.currentTimeMillis());
                return invokeWithFallback(invoker);
            }
            // 未达阈值或未启用备供应商：把原始异常抛出去（让上层感知真实原因）
            throw e instanceof RuntimeException ? (RuntimeException) e
                    : new IllegalStateException("LLM 调用失败", e);
        }
    }

    /**
     * 用备供应商执行
     *
     * <h3>已知局限（如实记录）</h3>
     * <p>当前实现里「备供应商」是通过<b>配置切换</b>实现的（改 {@code buildcloud.ai.chat.base-url/model/api-key}），
     * 而不是在同一个进程内同时持有两个客户端实例。原因：</p>
     * <ul>
     *   <li>{@code QwenChatService} 与 {@code MockChatService} 是互斥装配的
     *       （{@code @ConditionalOnProperty}），一个进程只有一个 ChatService；</li>
     *   <li>要真正「同时持有两个」，需要把两个实现改成**按配置构造的工厂**，
     *       而不是 Spring 组件。这是一次结构性重构，当前优先保证主链路稳定，
     *       故记为**待办**（见 plan-w7 遗留）。</li>
     * </ul>
     * <p>所以本类的价值在于：**失败计数 + 熔断状态机 + 可观测日志**，这部分逻辑完整可测；
     * 真正「双客户端双活」留待后续。</p>
     *
     * @param invoker 调用逻辑
     * @return 结果
     */
    private <T> T invokeWithFallback(ChatInvoker<T> invoker) {
        AiProperties.Fallback cfg = properties.getFallback();
        log.warn("[failover][使用备供应商] provider={} model={}", cfg.getProvider(), cfg.getModel());
        ChatService service = chatServiceProvider.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("备供应商不可用");
        }
        return invoker.invoke(service);
    }

    /**
     * 当前状态（健康检查接口用）
     */
    public FailoverStatus status() {
        FailoverStatus s = new FailoverStatus();
        s.setUsingFallback(usingFallback);
        s.setConsecutiveFailures(consecutiveFailures.get());
        s.setFallbackEnabled(Boolean.TRUE.equals(properties.getFallback().getEnabled()));
        s.setPrimaryModel(properties.getModel());
        s.setFallbackModel(properties.getFallback().getModel());
        return s;
    }

    /** 调用逻辑（允许抛异常，由 execute 捕获做故障切换判断） */
    @FunctionalInterface
    public interface ChatInvoker<T> {
        T invoke(ChatService service);
    }

    /** 故障切换状态 */
    @lombok.Data
    public static class FailoverStatus {
        private boolean usingFallback;
        private int consecutiveFailures;
        private boolean fallbackEnabled;
        private String primaryModel;
        private String fallbackModel;
    }

    /** 供测试重置状态 */
    void resetForTest() {
        consecutiveFailures.set(0);
        usingFallback = false;
        lastPrimaryProbeAt.set(0);
    }

    /** 供测试注入状态 */
    void setStateForTest(int failures, boolean fallback) {
        consecutiveFailures.set(failures);
        usingFallback = fallback;
    }

    List<String> describeProviders() {
        return List.of(properties.getModel(), properties.getFallback().getModel());
    }
}
