package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.service.agent.tool.Tool;
import com.buildcloud.ai.service.agent.tool.ToolRegistry;
import com.buildcloud.ai.service.chat.ChatService;
import com.buildcloud.ai.service.chat.MockChatService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 循环单元测试（W8-P12，P1）
 *
 * <p>用 MockChatService（不调外部 API、不花钱），只验证循环的**调度逻辑**：
 * 退出边界、工具执行、兜底。工具调用的真实协议（tool_calls 解析）在集成测试里
 * 用真实模型验证。</p>
 *
 * @author buildcloud
 */
public class AgentLoopServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();


    /** 一个可编程的 ChatService 桩：按脚本返回 tool_calls 或最终回答 */
    private static class ScriptedChatService implements ChatService {
        private final List<ChatService.ToolChatResponse> script;
        private int callIndex = 0;

        ScriptedChatService(List<ChatService.ToolChatResponse> script) {
            this.script = script;
        }

        @Override
        public ChatService.ToolChatResponse chatWithTools(
                List<ChatMessage> messages, List<String> tools) {
            if (callIndex < script.size()) {
                return script.get(callIndex++);
            }
            // 脚本耗尽：返回最终回答（兜底）
            ChatService.ToolChatResponse r = new ChatService.ToolChatResponse();
            r.setContent("脚本耗尽后的兜底回答");
            return r;
        }

        @Override public ChatResponse chat(List<ChatMessage> messages) { throw new UnsupportedOperationException(); }
        @Override public void streamChat(List<ChatMessage> m, DeltaConsumer d, CompleteConsumer c) { throw new UnsupportedOperationException(); }
        @Override public String modelName() { return "scripted"; }
    }

    private ChatService.ToolChatResponse toolCallResp(String id, String name, String args) {
        ChatService.ToolChatResponse r = new ChatService.ToolChatResponse();
        r.setContent("");
        ChatService.ToolCall tc = new ChatService.ToolCall();
        tc.setId(id);
        tc.setName(name);
        tc.setArguments(args);
        r.setToolCalls(List.of(tc));
        r.setPromptTokens(10);
        r.setCompletionTokens(5);
        return r;
    }

    private ChatService.ToolChatResponse finalResp(String content) {
        ChatService.ToolChatResponse r = new ChatService.ToolChatResponse();
        r.setContent(content);
        r.setToolCalls(java.util.Collections.emptyList());
        r.setPromptTokens(10);
        r.setCompletionTokens(20);
        return r;
    }

    @Test
    @DisplayName("边界1：模型直接回答，无工具调用 → 正常结束")
    public void testNoToolCall() {
        ChatService chat = new ScriptedChatService(List.of(finalResp("直接回答")));
        ToolRegistry registry = new ToolRegistry(null, mapper);
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult result = loop.run("今天天气？", 1L);

        assertEquals("直接回答", result.getContent());
        assertEquals(1, result.getIterations());
        assertEquals(0, result.getToolInvocations());
        assertFalse(result.isDegraded());
    }

    @Test
    @DisplayName("工具调用：模型先要调工具，再给最终回答")
    public void testToolCallThenAnswer() {
        // 第一次：调 query_project；第二次：最终回答
        ChatService chat = new ScriptedChatService(List.of(
                toolCallResp("call_1", "query_project", "{\"status\":2}"),
                finalResp("有 3 个执行中的项目")));
        ToolRegistry registry = new ToolRegistry(null, mapper);
        // 用与脚本一致的名字覆盖真实 query_project（真实工具需要 JdbcTemplate）
        registry.register(new Tool() {
            @Override public String name() { return "query_project"; }
            @Override public String description() { return "桩"; }
            @Override public String parametersSchema() {
                return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
            }
            @Override public String execute(JsonNode arguments, ToolContext context) {
                return "项目#1 项目#2 项目#3";
            }
        });
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult result = loop.run("有哪些执行中的项目", 1L);

        assertEquals("有 3 个执行中的项目", result.getContent());
        assertEquals(2, result.getIterations());
        assertEquals(1, result.getToolInvocations());
        assertFalse(result.isDegraded());
    }

    @Test
    @DisplayName("边界3：达到最大迭代次数 → 强制结束并标记 degraded")
    public void testMaxIterations() {
        // 连续 5 次都要调工具（死循环），脚本 5 次后耗尽
        ChatService chat = new ScriptedChatService(List.of(
                toolCallResp("c1", "query_project", "{}"),
                toolCallResp("c2", "query_project", "{}"),
                toolCallResp("c3", "query_project", "{}"),
                toolCallResp("c4", "query_project", "{}"),
                toolCallResp("c5", "query_project", "{}")));
        ToolRegistry registry = new ToolRegistry(null, mapper);
        // 覆盖 query_project，返回固定结果（避免真实工具访问 null JdbcTemplate）
        registry.register(new Tool() {
            @Override public String name() { return "query_project"; }
            @Override public String description() { return "桩"; }
            @Override public String parametersSchema() {
                return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
            }
            @Override public String execute(JsonNode arguments, ToolContext context) { return "结果"; }
        });
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult result = loop.run("触发死循环", 1L);

        assertTrue(result.isDegraded(), "达到迭代上限应标记 degraded");
        assertEquals(5, result.getIterations());
        assertTrue(result.getContent().contains("已尽力"), "应返回兜底话术");
    }

    @Test
    @DisplayName("边界4：ChatService 抛异常 → 兜底返回，不崩")
    public void testExceptionFallback() {
        ChatService chat = new ScriptedChatService(List.of()) {
            @Override
            public ChatService.ToolChatResponse chatWithTools(
                    List<ChatMessage> messages, List<String> tools) {
                throw new IllegalStateException("模型服务不可用");
            }
        };
        ToolRegistry registry = new ToolRegistry(null, mapper);
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult result = loop.run("任何问题", 1L);

        assertTrue(result.isDegraded());
        assertTrue(result.getContent().contains("异常"));
        assertNotNull(result.getTraceId(), "应有 traceId");
    }

    @Test
    @DisplayName("traceId 唯一且非空")
    public void testTraceIdPresent() {
        ChatService chat = new ScriptedChatService(List.of(finalResp("回答")));
        ToolRegistry registry = new ToolRegistry(null, mapper);
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult r1 = loop.run("问题A", 1L);
        AgentLoopService.AgentResult r2 = loop.run("问题B", 1L);

        assertNotNull(r1.getTraceId());
        assertNotNull(r2.getTraceId());
        assertNotEquals(r1.getTraceId(), r2.getTraceId(), "两次调用 traceId 应不同");
    }

    @Test
    @DisplayName("工具查无数据：如实返回，不编造（结果透传）")
    public void testToolEmptyResultPassThrough() {
        ChatService chat = new ScriptedChatService(List.of(
                toolCallResp("c1", "query_project", "{}"),
                finalResp("没有找到项目")));
        ToolRegistry registry = new ToolRegistry(null, mapper);
        // 用与脚本调用一致的工具名覆盖真实 query_project（真实工具需要 JdbcTemplate）
        registry.register(new Tool() {
            @Override public String name() { return "query_project"; }
            @Override public String description() { return "桩"; }
            @Override public String parametersSchema() {
                return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
            }
            @Override public String execute(JsonNode arguments, ToolContext context) {
                return "没有找到符合条件的项目。";
            }
        });
        AgentLoopService loop = new AgentLoopService(chat, registry, mapper);

        AgentLoopService.AgentResult result = loop.run("查个不存在的项目", 1L);

        // 工具结果「没有找到」被透传，循环未因空结果崩溃
        assertEquals(2, result.getIterations());
        assertNotNull(result.getToolLogs());
        assertEquals(1, result.getToolLogs().size());
        assertTrue(result.getToolLogs().get(0).getResult().contains("没有找到"));
    }
}
