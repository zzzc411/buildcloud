package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.agent.tool.Tool;
import com.buildcloud.ai.service.agent.tool.ToolRegistry;
import com.buildcloud.ai.service.chat.ChatService;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 循环真实模型集成测试（W8-P12，P1）
 *
 * <p><b>为什么需要它</b>：单测用 ScriptedChatService 只能验证「调度逻辑」，
 * 但「qwen-flash 是否真的会触发工具调用、tool_calls 协议是否正确」只有真实模型能验证。
 * 这是 P1 的核心风险点。</p>
 *
 * <p><b>成本</b>：一次循环约 500-1500 token，需要设 {@code BC_TEST_REAL_AI=true}
 * 才执行。不满足条件时 skip。</p>
 *
 * @author buildcloud
 */
public class AgentLoopRealIntegrationTest {

    private QwenChatService chatService;
    private ToolRegistry toolRegistry;
    private AgentLoopService loop;
    private AiProperties props;

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过：设 BC_TEST_REAL_AI=true 才执行（真实模型，消耗 token）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
        props.getChat().setProvider("qwen");
        props.getChat().setModel("qwen-flash");
        props.getChat().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getChat().setApiKey(apiKey);
        props.getChat().setMaxTokens(500);
        props.getChat().setTemperature(0.1);
        props.getChat().setTimeoutSeconds(60);

        ObjectMapper mapper = new ObjectMapper();
        chatService = new QwenChatService(props, mapper);
        // 用一个桩工具（避免依赖真实数据库），只验证「模型能发起工具调用 + 循环能执行」
        toolRegistry = new ToolRegistry(null, mapper);
        toolRegistry.register(new Tool() {
            @Override public String name() { return "get_server_time"; }
            @Override public String description() {
                return "获取当前服务器时间。当用户问「现在几点」「当前时间」时使用。";
            }
            @Override public String parametersSchema() {
                return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
            }
            @Override public String execute(JsonNode arguments, ToolContext context) {
                return java.time.LocalDateTime.now().toString();
            }
        });
        loop = new AgentLoopService(chatService, toolRegistry, mapper);
    }

    @Test
    @DisplayName("真实模型：问时间应触发 get_server_time 工具")
    public void testRealToolCall() {
        AgentLoopService.AgentResult result = loop.run("现在几点了？", 1L);

        System.out.println("\n========== 真实模型 Agent 循环结果 ==========");
        System.out.println("traceId: " + result.getTraceId());
        System.out.println("迭代次数: " + result.getIterations());
        System.out.println("工具调用次数: " + result.getToolInvocations());
        System.out.println("是否降级: " + result.isDegraded());
        System.out.println("token: " + result.totalTokens());
        System.out.println("回答: " + result.getContent());
        if (result.getToolLogs() != null) {
            result.getToolLogs().forEach(t ->
                    System.out.println("  [工具] " + t.getName() + " → " + t.getResult()));
        }

        // 关键断言：真实模型应该能触发工具调用
        assertTrue(result.getToolInvocations() > 0,
                "真实模型应该调用 get_server_time 工具，但实际调用 " + result.getToolInvocations() + " 次");
        assertFalse(result.isDegraded(), "不应降级");
        assertFalse(result.getContent().isBlank(), "应有最终回答");
    }
}
