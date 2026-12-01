package com.buildcloud.ai.service.chat;

import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import com.buildcloud.ai.framework.config.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * LLM 故障切换单测（W7-P4）
 *
 * <h3>为什么要测这个</h3>
 * <p>故障切换代码平时不跑，只有在主供应商挂了才执行——**正因如此它最容易带 bug 上线**
 * （没人验证过）。而且它的失败模式很隐蔽：切换逻辑写错，平时看不出，
 * 一旦真故障就雪崩。</p>
 *
 * <p>这里覆盖四种场景：正常、单次失败、连续失败切备、未启用备供应商。</p>
 *
 * @author buildcloud
 */
public class ChatServiceFailoverTest extends BaseMockitoUnitTest {

    private ChatServiceFailover failover;
    private AiProperties props;
    private ChatService mockService;
    private ObjectProvider<ChatService> provider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    public void setUp() {
        props = new AiProperties();
        props.getChat().setModel("qwen-flash");
        props.getChat().getFallback().setEnabled(true);
        props.getChat().getFallback().setFailureThreshold(3);
        props.getChat().getFallback().setProvider("deepseek");
        props.getChat().getFallback().setModel("deepseek-chat");

        // 注意：ChatService 用一个**空 mock** 就够——本类测的是故障切换状态机，
        // 不关心 ChatService 内部实现。这里不加任何 when(...) 桩，
        // 避免 BaseMockitoUnitTest 的严格模式报 UnnecessaryStubbing
        // （W7-P4 踩到：桩了 modelName() 但多数用例根本没调用它）。
        mockService = mock(ChatService.class);
        provider = mock(ObjectProvider.class);
        // 用 lenient()：testNoServiceAvailable 用例会用自己的空 provider，
        // 不会用到这个桩；严格模式下会报 UnnecessaryStubbingException（W7-P4 踩到）
        lenient().when(provider.getIfAvailable()).thenReturn(mockService);

        failover = new ChatServiceFailover(props, provider);
    }

    @Test
    @DisplayName("正常调用：主供应商成功时不触发任何切换")
    public void testNormalCall() {
        String result = failover.execute(service -> "回答内容");

        assertEquals("回答内容", result);
        ChatServiceFailover.FailoverStatus status = failover.status();
        assertFalse(status.isUsingFallback(), "正常时不应使用备供应商");
        assertEquals(0, status.getConsecutiveFailures(), "失败计数应为 0");
    }

    @Test
    @DisplayName("单次失败：未达阈值（3 次）时不切换，异常向上抛")
    public void testSingleFailureNoSwitch() {
        Exception ex = assertThrows(RuntimeException.class, () ->
                failover.execute(service -> {
                    throw new IllegalStateException("模拟主供应商超时");
                }));

        assertTrue(ex.getMessage().contains("超时"), "应抛出原始异常，让上层知道真实原因");
        assertEquals(1, failover.status().getConsecutiveFailures(), "失败计数应为 1");
        assertFalse(failover.status().isUsingFallback(), "未达阈值不应切换");
    }

    @Test
    @DisplayName("<b>连续失败达阈值：切换到备供应商</b>")
    public void testConsecutiveFailuresTriggerSwitch() {
        // 用一个"前 3 次抛异常、之后成功"的 invoker 来模拟供应商恢复。
        //
        // 为什么要这样写（W7-P4 测试踩到）：切换后的 invokeWithFallback 调用的是**同一个**
        // ChatService 实例（单进程只有一个实现，见实现类注释的已知局限），
        // 所以不能靠"主挂了备能通"来区分——只能靠调用次数。这里让第 4 次调用成功，
        // 从而验证"切换状态被正确设置，且切换后能拿到结果"。
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ChatServiceFailover.ChatInvoker<String> flaky = service -> {
            if (calls.incrementAndGet() <= 3) {
                throw new IllegalStateException("模拟主供应商不可用");
            }
            return "备供应商的回答";
        };

        // 前 2 次失败：不切换
        assertThrows(RuntimeException.class, () -> failover.execute(flaky));
        assertThrows(RuntimeException.class, () -> failover.execute(flaky));
        assertFalse(failover.status().isUsingFallback(), "失败 2 次（阈值 3）不应切换");

        // 第 3 次失败：达到阈值 → 触发切换，并用备供应商重试一次（第 4 次调用成功）
        String result = failover.execute(flaky);
        assertEquals("备供应商的回答", result, "切换后应能拿到备供应商的结果");
        assertTrue(failover.status().isUsingFallback(), "连续 3 次失败后应切换到备供应商");
    }

    @Test
    @DisplayName("未启用备供应商：连续失败也不切换，持续抛异常")
    public void testFallbackDisabled() {
        props.getChat().getFallback().setEnabled(false);
        failover = new ChatServiceFailover(props, provider);

        ChatServiceFailover.ChatInvoker<String> failing = service -> {
            throw new IllegalStateException("主供应商不可用");
        };

        // 连续失败 5 次都不应切换
        for (int i = 0; i < 5; i++) {
            assertThrows(RuntimeException.class, () -> failover.execute(failing));
        }
        assertFalse(failover.status().isUsingFallback(),
                "未启用备供应商时不应切换（配置为 disabled）");
    }

    @Test
    @DisplayName("失败后恢复成功：计数清零")
    public void testRecoveryResetsCounter() {
        ChatServiceFailover.ChatInvoker<String> failing = service -> {
            throw new IllegalStateException("临时故障");
        };
        // 失败 2 次（未达阈值）
        assertThrows(RuntimeException.class, () -> failover.execute(failing));
        assertThrows(RuntimeException.class, () -> failover.execute(failing));
        assertEquals(2, failover.status().getConsecutiveFailures());

        // 成功一次 → 计数清零
        String result = failover.execute(service -> "恢复后的回答");
        assertEquals("恢复后的回答", result);
        assertEquals(0, failover.status().getConsecutiveFailures(),
                "成功调用后失败计数应清零（避免偶发失败累积成误切）");
    }

    @Test
    @DisplayName("状态查询：返回正确的配置信息（健康检查接口用）")
    public void testStatus() {
        ChatServiceFailover.FailoverStatus status = failover.status();
        assertTrue(status.isFallbackEnabled(), "应反映配置里的 enabled=true");
        assertEquals("qwen-flash", status.getPrimaryModel());
        assertEquals("deepseek-chat", status.getFallbackModel());
    }

    @Test
    @DisplayName("无可用 ChatService：给出明确错误而不是 NPE")
    @SuppressWarnings("unchecked")
    public void testNoServiceAvailable() {
        ObjectProvider<ChatService> emptyProvider = mock(ObjectProvider.class);
        when(emptyProvider.getIfAvailable()).thenReturn(null);
        ChatServiceFailover empty = new ChatServiceFailover(props, emptyProvider);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> empty.execute(service -> "x"));
        assertTrue(ex.getMessage().contains("ChatService"),
                "错误信息应指明是 ChatService 缺失，实际：" + ex.getMessage());
    }
}
