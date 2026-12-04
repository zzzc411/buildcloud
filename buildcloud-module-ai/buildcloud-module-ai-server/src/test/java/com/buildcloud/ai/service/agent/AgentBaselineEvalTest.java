package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.agent.tool.ToolRegistry;
import com.buildcloud.ai.service.chat.ChatService;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.buildcloud.ai.service.memory.ContextCompressor;
import com.buildcloud.ai.service.memory.MemoryScorer;
import com.buildcloud.ai.service.prompt.PromptManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 基线评测集成测试（W8-P12，P5）
 *
 * <p><b>这是改提示词 / 改记忆策略 / 改工具后必须跑的回归基线。</b></p>
 *
 * <p>用真实模型跑 12 条用例，衡量：</p>
 * <ul>
 *   <li>工具选择准确率——该调工具时调了没有</li>
 *   <li>工具误用率——不该调时乱调了没有</li>
 *   <li>降级率——循环是否异常退出</li>
 * </ul>
 *
 * <p>成本：约 15k token。需要 {@code BC_TEST_REAL_AI=true}。</p>
 *
 * @author buildcloud
 */
public class AgentBaselineEvalTest {

    private AgentEvalRunner runner;

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过：设 BC_TEST_REAL_AI=true 才执行（真实模型，消耗 token）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        AiProperties props = new AiProperties();
        props.getChat().setProvider("qwen");
        props.getChat().setModel("qwen-flash");
        props.getChat().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getChat().setApiKey(apiKey);
        props.getChat().setMaxTokens(500);
        props.getChat().setTemperature(0.1);
        props.getChat().setTimeoutSeconds(60);

        ObjectMapper mapper = new ObjectMapper();
        ChatService chat = new QwenChatService(props, mapper);

        // 工具注册表：用真实 JdbcTemplate 才能真查库（评测 A01-A04 需要）
        // 但单测环境可能没有数据源，这里用 no-op JdbcTemplate（工具会返回"没有找到"，仍能验证是否调了）
        ToolRegistry registry = new ToolRegistry(null, mapper);

        PromptManager promptManager = new PromptManager("v1");
        ContextCompressor compressor = new ContextCompressor(chat);

        AgentLoopService loop = new AgentLoopService(chat, registry, mapper,
                null, compressor, promptManager,
                new AgentPlanner(chat), new ConfirmationManager());
        runner = new AgentEvalRunner(loop);
    }

    @Test
    @DisplayName("Agent 基线评测：12 例全跑，输出工具选择准确率")
    public void testBaselineEval() {
        AgentEvalRunner.EvalReport report = runner.runAll(1L, 1L);

        // 打印完整报告供人工查看
        System.out.println("\n" + report.render());

        // ---------- 断言（基线阈值） ----------
        assertEquals(12, report.getTotal(), "用例总数应为 12");

        // 工具选择准确率：至少 75%（允许模型在边界用例上有判断差异）
        assertTrue(report.getToolAccuracy() >= 0.75,
                "工具选择准确率应 ≥75%，实际 " + String.format("%.2f%%", report.getToolAccuracy() * 100));

        // 误用率：不该调工具时不该乱调，应 ≤30%
        assertTrue(report.getMisuseRate() <= 0.30,
                "工具误用率应 ≤30%，实际 " + String.format("%.2f%%", report.getMisuseRate() * 100));

        // 降级率：不该有循环异常，应 ≤20%
        assertTrue(report.getDegradeRate() <= 0.20,
                "降级率应 ≤20%，实际 " + String.format("%.2f%%", report.getDegradeRate() * 100));

        // 提示词版本应被记录
        assertEquals("v1", report.getPromptVersion(), "应记录提示词版本 v1");
    }
}
