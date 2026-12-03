package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.service.agent.tool.Tool;
import com.buildcloud.ai.service.agent.tool.ToolRegistry;
import com.buildcloud.ai.service.chat.ChatService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单智能体 Agent 循环（W8-P12，P1 最小闭环）
 *
 * <h3>循环流程</h3>
 * <pre>
 *   用户问题
 *     ↓ 组装 messages（system + 历史 + 用户问题）
 *   ① chatWithTools（带工具定义）
 *     ↓
 *   ② 模型返回 tool_calls？
 *     ├─ 是 → ③ 执行工具 → 结果回传 → 回到①（迭代+1，受 maxIterations 限制）
 *     └─ 否 → ④ 输出最终回答
 * </pre>
 *
 * <h3>退出循环的边界（P1 只做核心几条，后续 P5 扩展）</h3>
 * <ul>
 *   <li>模型无 tool_calls → 正常结束</li>
 *   <li>达到 maxIterations（默认 5）→ 强制结束</li>
 *   <li>工具执行异常 → 把错误回传给模型，让它修正（最多重试 maxToolRetries 次）</li>
 * </ul>
 *
 * <h3>诚实原则</h3>
 * <p>工具查无数据 → 返回「未找到」给模型，绝不编造。本类只做「调度」，
 * 不篡改工具返回的任何内容。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class AgentLoopService {

    /** 最大迭代次数（防死循环） */
    private static final int MAX_ITERATIONS = 5;

    private final ChatService chatService;
    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;

    public AgentLoopService(ChatService chatService, ToolRegistry toolRegistry,
                            ObjectMapper objectMapper) {
        this.chatService = chatService;
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
    }

    /**
     * 执行 Agent 循环
     *
     * @param question 用户问题
     * @param tenantId 租户编号
     * @return 最终回答
     */
    public AgentResult run(String question, Long tenantId) {
        long start = System.currentTimeMillis();
        String traceId = java.util.UUID.randomUUID().toString();
        log.info("[agent][开始] traceId={} question={}", traceId, abbreviate(question));

        // 组装初始 messages
        List<ChatService.ChatMessage> messages = new ArrayList<>();
        messages.add(ChatService.ChatMessage.system(buildSystemPrompt()));
        messages.add(ChatService.ChatMessage.user(question));

        List<String> toolDefs = toolRegistry.toolDefinitions();
        Tool.ToolContext toolContext = Tool.ToolContext.of(tenantId);

        int iteration = 0;
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        List<ToolInvocationLog> toolLogs = new ArrayList<>();

        try {
            while (iteration < MAX_ITERATIONS) {
                iteration++;
                log.info("[agent][迭代 {}] traceId={} messages={} tools={}",
                        iteration, traceId, messages.size(), toolDefs.size());

                ChatService.ToolChatResponse resp = chatService.chatWithTools(messages, toolDefs);
                totalPromptTokens += resp.getPromptTokens() == null ? 0 : resp.getPromptTokens();
                totalCompletionTokens += resp.getCompletionTokens() == null ? 0 : resp.getCompletionTokens();

                // ---------- 边界1：模型直接回答，无工具调用 ----------
                if (!resp.hasToolCalls()) {
                    String content = resp.getContent() == null ? "" : resp.getContent();
                    if (content.isBlank()) {
                        // 极端情况：无 content 也无 tool_calls，视为模型异常
                        content = "抱歉，模型没有返回有效回答。请重试。";
                    }
                    log.info("[agent][结束] traceId={} 迭代={} 有最终回答", traceId, iteration);
                    return buildResult(content, traceId, iteration, totalPromptTokens,
                            totalCompletionTokens, toolLogs, start, false);
                }

                // ---------- 边界2：执行工具 ----------
                // 先把 assistant 的 tool_calls 消息回传给模型（协议要求：必须带完整 tool_calls）
                messages.add(ChatService.ChatMessage.assistantWithToolCalls(
                        resp.getContent(), resp.getToolCalls()));

                for (ChatService.ToolCall call : resp.getToolCalls()) {
                    ToolInvocationLog tlog = new ToolInvocationLog();
                    tlog.name = call.getName();
                    tlog.arguments = call.getArguments();
                    long t0 = System.currentTimeMillis();

                    // 工具执行：参数错误由外层循环让模型修正（不在这里递归重试，避免死循环）
                    String toolResult = executeTool(call, toolContext);

                    tlog.result = toolResult;
                    tlog.elapsedMs = System.currentTimeMillis() - t0;
                    toolLogs.add(tlog);

                    // 把工具结果回传给模型
                    messages.add(ChatService.ChatMessage.tool(
                            call.getId(), call.getName(), toolResult));
                }
            }

            // ---------- 边界3：达到最大迭代次数 ----------
            log.warn("[agent][达到迭代上限] traceId={} iterations={}", traceId, MAX_ITERATIONS);
            return buildResult("已尽力检索，但问题可能需要更多信息才能准确回答。"
                            + "请补充细节或换个问法。", traceId, iteration, totalPromptTokens,
                    totalCompletionTokens, toolLogs, start, true);

        } catch (Exception e) {
            // ---------- 边界4：全链路兜底 ----------
            log.error("[agent][异常兜底] traceId={}", traceId, e);
            return buildResult("处理过程中出现异常，未能完成回答。原因：" + e.getMessage(),
                    traceId, iteration, totalPromptTokens, totalCompletionTokens,
                    toolLogs, start, true);
        }
    }

    /**
     * 执行单个工具
     *
     * <p><b>参数错误的重试策略</b>：不在本方法里递归重试，而是把工具返回的「错误：参数缺失」
     * 直接作为 tool 消息回传给模型，由外层 while 循环让模型在下一轮**修正参数后重新调用**。
     * 这是 OpenAI function calling 的标准做法，且天然受 MAX_ITERATIONS 约束，不会死循环。</p>
     */
    private String executeTool(ChatService.ToolCall call, Tool.ToolContext toolContext) {
        JsonNode arguments;
        try {
            arguments = objectMapper.readTree(call.getArguments());
        } catch (Exception e) {
            return "错误：工具参数不是合法 JSON：" + call.getArguments();
        }
        try {
            return toolRegistry.execute(call.getName(), arguments, toolContext);
        } catch (Exception e) {
            // 工具执行抛异常也要回传给模型，而不是让整个循环崩溃
            log.warn("[agent][工具执行异常] tool={}", call.getName(), e);
            return "工具执行失败：" + e.getMessage();
        }
    }

    private AgentResult buildResult(String content, String traceId, int iteration,
                                    int promptTokens, int completionTokens,
                                    List<ToolInvocationLog> toolLogs, long start, boolean degraded) {
        AgentResult r = new AgentResult();
        r.setContent(content);
        r.setTraceId(traceId);
        r.setIterations(iteration);
        r.setPromptTokens(promptTokens);
        r.setCompletionTokens(completionTokens);
        r.setToolInvocations(toolLogs.size());
        r.setDegraded(degraded);
        r.setLatencyMs(System.currentTimeMillis() - start);
        r.setToolLogs(toolLogs);
        return r;
    }

    private String buildSystemPrompt() {
        // P1 用硬编码提示词；P5 做版本化
        return "你是「筑云」建筑工程项目管理平台的智能助手。你的职责是：\n"
                + "1. 回答关于建筑工程规范、材料验收、施工管理的问题（优先从知识库检索）；\n"
                + "2. 当用户询问项目、库存、申领单等业务数据时，使用提供的工具查询数据库，如实返回结果；\n"
                + "3. 查询不到数据时如实说「未找到」，绝不编造数字；\n"
                + "4. 回答要简洁、准确，涉及数据的回答要注明来源（工具查询或知识库引用）。";
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 40 ? s : s.substring(0, 40) + "...");
    }

    /** 工具调用日志（观测用） */
    @lombok.Data
    public static class ToolInvocationLog {
        private String name;
        private String arguments;
        private String result;
        private long elapsedMs;
        private int retried;
    }

    /** Agent 执行结果 */
    @lombok.Data
    public static class AgentResult {
        private String content;
        private String traceId;
        private int iterations;
        private int promptTokens;
        private int completionTokens;
        private int toolInvocations;
        private boolean degraded;
        private long latencyMs;
        private List<ToolInvocationLog> toolLogs;

        public int totalTokens() {
            return promptTokens + completionTokens;
        }
    }
}
