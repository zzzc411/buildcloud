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
    /** 记忆服务（P3）；为 null 时不使用记忆（如单测场景） */
    private final com.buildcloud.ai.service.memory.MemoryService memoryService;
    /** 上下文压缩器（P4）；为 null 时不压缩 */
    private final com.buildcloud.ai.service.memory.ContextCompressor contextCompressor;
    /** 提示词管理器（P5）；为 null 时用内置简短提示词 */
    private final com.buildcloud.ai.service.prompt.PromptManager promptManager;

    /**
     * 完整构造器（Spring 用）
     *
     * <p>注意：本类有多个构造器，必须给 Spring 用的这个标注 {@code @Autowired}，
     * 否则 Spring 会退化为「找无参构造器」→ {@code NoSuchMethodException}
     * （这个坑在 W8 的 DocumentVectorizeService 上踩过，见 lessons-learned L2-36）。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired
    public AgentLoopService(ChatService chatService, ToolRegistry toolRegistry,
                            ObjectMapper objectMapper,
                            com.buildcloud.ai.service.memory.MemoryService memoryService,
                            com.buildcloud.ai.service.memory.ContextCompressor contextCompressor,
                            com.buildcloud.ai.service.prompt.PromptManager promptManager) {
        this.chatService = chatService;
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
        this.memoryService = memoryService;
        this.contextCompressor = contextCompressor;
        this.promptManager = promptManager;
    }

    /**
     * 简化构造器（单测用：不带记忆、压缩与提示词文件）
     */
    public AgentLoopService(ChatService chatService, ToolRegistry toolRegistry,
                            ObjectMapper objectMapper) {
        this(chatService, toolRegistry, objectMapper, null, null, null);
    }

    /**
     * 执行 Agent 循环
     *
     * @param question 用户问题
     * @param tenantId 租户编号
     * @return 最终回答
     */
    public AgentResult run(String question, Long tenantId) {
        return run(question, tenantId, null, null);
    }

    /**
     * 执行 Agent 循环（带记忆）
     *
     * @param question  用户问题
     * @param tenantId  租户编号
     * @param userId    用户编号（用于召回长期记忆；为空则不带记忆）
     * @param sessionId 会话编号（用于读短期记忆；为空则不带记忆）
     * @return 最终回答
     */
    public AgentResult run(String question, Long tenantId, Long userId, Long sessionId) {
        long start = System.currentTimeMillis();
        String traceId = java.util.UUID.randomUUID().toString();
        log.info("[agent][开始] traceId={} question={} userId={} sessionId={}",
                traceId, abbreviate(question), userId, sessionId);

        // 组装初始 messages：系统提示词（含长期记忆）+ 短期记忆历史 + 当前问题
        List<ChatService.ChatMessage> messages = new ArrayList<>();
        messages.add(ChatService.ChatMessage.system(buildSystemPrompt(tenantId, userId)));

        // 短期记忆：最近 N 轮原文（P3）
        if (memoryService != null && sessionId != null) {
            List<com.buildcloud.ai.dal.dataobject.session.ChatMessageDO> history =
                    memoryService.getShortTerm(sessionId);
            for (com.buildcloud.ai.dal.dataobject.session.ChatMessageDO h : history) {
                if ("user".equals(h.getRole())) {
                    messages.add(ChatService.ChatMessage.user(h.getContent()));
                } else if ("assistant".equals(h.getRole())) {
                    messages.add(ChatService.ChatMessage.assistant(h.getContent()));
                }
            }
            if (!history.isEmpty()) {
                log.info("[agent][已加载短期记忆 {} 条] traceId={}", history.size(), traceId);
            }
        }

        messages.add(ChatService.ChatMessage.user(question));

        // ---------- 上下文压缩（P4）----------
        // 在首次调模型前检查 token 预算：超阈值就先摘要/裁剪，避免打满窗口
        CompressInfo compressInfo = null;
        if (contextCompressor != null) {
            try {
                com.buildcloud.ai.service.memory.ContextCompressor.CompressResult cr =
                        contextCompressor.compress(messages);
                if (cr.compressed) {
                    messages = new ArrayList<>(cr.messages);
                    compressInfo = new CompressInfo(cr.level, cr.beforeTokens, cr.afterTokens);
                    log.info("[agent][上下文已压缩 {} {}→{} tokens] traceId={}",
                            cr.level, cr.beforeTokens, cr.afterTokens, traceId);
                }
            } catch (Exception e) {
                // 压缩失败不该阻断问答：继续用原消息（最多是超限风险）
                log.warn("[agent][上下文压缩失败，继续用原消息] traceId={}", traceId, e);
            }
        }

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
                            totalCompletionTokens, toolLogs, start, false, compressInfo);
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
                    totalCompletionTokens, toolLogs, start, true, compressInfo);

        } catch (Exception e) {
            // ---------- 边界4：全链路兜底 ----------
            log.error("[agent][异常兜底] traceId={}", traceId, e);
            return buildResult("处理过程中出现异常，未能完成回答。原因：" + e.getMessage(),
                    traceId, iteration, totalPromptTokens, totalCompletionTokens,
                    toolLogs, start, true, compressInfo);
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
                                    List<ToolInvocationLog> toolLogs, long start, boolean degraded,
                                    CompressInfo compressInfo) {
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

    private String buildSystemPrompt(Long tenantId, Long userId) {
        StringBuilder sb = new StringBuilder();
        // 提示词从版本化资源加载（P5）：改提示词不用改代码，且能追溯版本
        if (promptManager != null) {
            sb.append(promptManager.getSystemPrompt());
        } else {
            sb.append("你是筑云平台的智能助手。需要业务数据时调用工具查询，查不到就如实说未找到。");
        }

        // 长期记忆注入（P3）：把用户的历史偏好/事实拼进提示词
        if (memoryService != null && userId != null) {
            String memoryPrompt = memoryService.renderMemoryPrompt(userId);
            if (memoryPrompt != null && !memoryPrompt.isBlank()) {
                sb.append(memoryPrompt);
            }
        }
        return sb.toString();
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
        /** 上下文压缩信息（P4，未压缩时为 null） */
        private CompressInfo compressInfo;
        /** 本次使用的系统提示词版本（P5，用于对照评测） */
        private String promptVersion;

        public int totalTokens() {
            return promptTokens + completionTokens;
        }
    }

    /**
     * 上下文压缩信息（P4）
     *
     * <p>暴露给调用方是为了可观测：能知道本次问答是否触发了摘要，
     * 以及压缩前后的 token 变化。</p>
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class CompressInfo {
        /** 压缩级别：llm-summary / hard-trim / llm-summary+trim */
        private String level;
        /** 压缩前 token */
        private int beforeTokens;
        /** 压缩后 token */
        private int afterTokens;
    }
}
