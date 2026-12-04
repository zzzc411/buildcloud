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

    /** 任务规划器（W8-P16，P3）；为 null 时不规划 */
    private final AgentPlanner planner;

    /** 高危操作确认管理器（W8-P16，P5）；为 null 时高危操作一律拒绝 */
    private final ConfirmationManager confirmationManager;

    /**
     * 工具并行执行线程池（W8-P16）
     *
     * <p><b>为什么固定 4 线程</b>：① 工具都是只读查询，4 个并发对 MySQL 毫无压力；
     * ② 云服务器只有 4 核，池子开大只会增加线程切换；③ 单轮工具调用通常 1-3 个，
     * 4 线程足够。用 daemon 线程避免阻止 JVM 退出。</p>
     */
    private static final java.util.concurrent.ExecutorService toolExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "agent-tool-exec");
                t.setDaemon(true);
                return t;
            });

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
                            com.buildcloud.ai.service.prompt.PromptManager promptManager,
                            AgentPlanner planner,
                            ConfirmationManager confirmationManager) {
        this.chatService = chatService;
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
        this.memoryService = memoryService;
        this.contextCompressor = contextCompressor;
        this.promptManager = promptManager;
        this.planner = planner;
        this.confirmationManager = confirmationManager;
    }

    /**
     * 简化构造器（单测用：不带记忆、压缩与提示词文件）
     */
    public AgentLoopService(ChatService chatService, ToolRegistry toolRegistry,
                            ObjectMapper objectMapper) {
        this(chatService, toolRegistry, objectMapper, null, null, null, null, null);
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
        return run(question, tenantId, userId, sessionId, null);
    }

    /**
     * 执行 Agent 循环（带事件监听，用于 SSE 流式）
     *
     * @param listener 事件监听器；为 null 时行为与三参版本一致
     */
    public AgentResult run(String question, Long tenantId, Long userId, Long sessionId,
                            AgentEventListener listener) {
        long start = System.currentTimeMillis();
        String traceId = java.util.UUID.randomUUID().toString();
        log.info("[agent][开始] traceId={} question={} userId={} sessionId={}",
                traceId, abbreviate(question), userId, sessionId);

        // 组装初始 messages：系统提示词（含长期记忆）+ 短期记忆历史 + 当前问题
        List<ChatService.ChatMessage> messages = new ArrayList<>();
        messages.add(ChatService.ChatMessage.system(buildSystemPrompt(tenantId, userId)));

        // ---------- 任务规划（W8-P16，P3）----------
        // 复杂问题先出计划，把计划注入 system 消息，后续循环按计划执行
        AgentPlanner.Plan plan = null;
        if (planner != null) {
            try {
                plan = planner.plan(question, false);
                if (plan.isNeeded() && !plan.getSteps().isEmpty()) {
                    messages.add(ChatService.ChatMessage.system(plan.render()));
                    log.info("[agent][已生成计划 {} 步] traceId={} reason={}",
                            plan.getSteps().size(), traceId, plan.getReason());
                }
            } catch (Exception e) {
                // 规划失败不阻断：退化为无计划执行
                log.warn("[agent][规划失败，退化为无计划执行] traceId={}", traceId, e);
                plan = null;
            }
        }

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

        // 工具调用保护（W8-P16）：单工具上限 / 总数上限 / 重复调用检测
        ToolCallGuard guard = new ToolCallGuard(objectMapper);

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

                // ---------- 边界2：执行工具（W8-P16：并行 + 保护）----------
                // 先把 assistant 的 tool_calls 消息回传给模型（协议要求：必须带完整 tool_calls）
                messages.add(ChatService.ChatMessage.assistantWithToolCalls(
                        resp.getContent(), resp.getToolCalls()));

                // 同一轮的多个工具并行执行（各自独立），结果按原顺序返回
                List<String> batchResults = executeToolBatch(
                        resp.getToolCalls(), toolContext, toolLogs, guard, listener);

                // 组装 tool 消息（必须与 tool_calls 顺序一一对应）
                List<ChatService.ToolCall> calls = resp.getToolCalls();
                for (int i = 0; i < calls.size(); i++) {
                    messages.add(ChatService.ChatMessage.tool(
                            calls.get(i).getId(), calls.get(i).getName(), batchResults.get(i)));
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

    /**
     * 执行一轮内的全部工具调用（W8-P16：并行 + 保护）
     *
     * <h3>并行策略</h3>
     * <p>同一轮里模型返回的多个 tool_call 是**互相独立**的（模型还没看到彼此的结果），
     * 所以可以并行执行。跨轮不能并行——下一轮依赖上一轮的结果。</p>
     *
     * <h3>保护策略</h3>
     * <p>每个调用先过 {@link ToolCallGuard}：超限 / 重复直接拒绝（返回错误文本给模型），
     * 不浪费一次真实执行。</p>
     *
     * <h3>顺序保证</h3>
     * <p>并行执行但**结果按原顺序返回**——因为 {@code tool_call_id} 必须一一对应，
     * 乱序会导致模型把工具结果对错调用。</p>
     */
    private List<String> executeToolBatch(List<ChatService.ToolCall> calls,
                                          Tool.ToolContext toolContext,
                                          List<ToolInvocationLog> toolLogs,
                                          ToolCallGuard guard,
                                          AgentEventListener listener) {
        int n = calls.size();

        // ① 先过保护检查（串行，很便宜）：决定哪些真正执行
        String[] results = new String[n];
        boolean[] toExecute = new boolean[n];
        for (int i = 0; i < n; i++) {
            ChatService.ToolCall call = calls.get(i);
            String rejected = guard.checkAndReserve(call.getName(), call.getArguments());
            if (rejected != null) {
                // 被拒绝：直接作为结果回传，不占线程
                results[i] = rejected;
                toExecute[i] = false;
                continue;
            }

            // ② 高危操作：先等人工确认（W8-P16，P5）
            Tool tool = toolRegistry.get(call.getName());
            if (tool != null && tool.requiresConfirmation()) {
                String confirmationId = java.util.UUID.randomUUID().toString();
                boolean approved = true;

                // 先推 confirm 事件（SSE 场景下前端据此弹窗）
                if (listener != null) {
                    final String cid = confirmationId;
                    safeFire(() -> listener.onNeedConfirm(cid, call.getName(),
                            call.getArguments(), tool.confirmationMessage()), "onNeedConfirm");
                }

                if (confirmationManager != null) {
                    approved = confirmationManager.awaitApproval(
                            confirmationId, call.getName(), call.getArguments(),
                            tool.confirmationMessage(),
                            ConfirmationManager.defaultTimeoutSeconds());
                } else {
                    // 单测场景没有确认管理器：默认拒绝，绝不默默放行高危操作
                    log.warn("[agent][无确认管理器，高危操作默认拒绝 tool={}]", call.getName());
                    approved = false;
                }

                if (!approved) {
                    results[i] = "【操作被拒绝】用户未批准该高危操作（" + call.getName()
                            + "），已取消执行。请告知用户操作未执行。";
                    toExecute[i] = false;
                    log.info("[agent][高危操作被拒绝 tool={}]", call.getName());
                    continue;
                }
                log.info("[agent][高危操作已批准 tool={}]", call.getName());
            }

            toExecute[i] = true;
        }

        // ② 并行执行被放行的调用
        List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!toExecute[i]) {
                continue;
            }
            final int idx = i;
            final ChatService.ToolCall call = calls.get(i);
            futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                long t0 = System.currentTimeMillis();
                if (listener != null) {
                    safeFire(() -> listener.onToolStart(call.getName(), call.getArguments()), "onToolStart");
                }
                String result = executeTool(call, toolContext);
                long elapsed = System.currentTimeMillis() - t0;
                results[idx] = result;
                synchronized (toolLogs) {
                    ToolInvocationLog tlog = new ToolInvocationLog();
                    tlog.setName(call.getName());
                    tlog.setArguments(call.getArguments());
                    tlog.setResult(result);
                    tlog.setElapsedMs(elapsed);
                    toolLogs.add(tlog);
                }
                if (listener != null) {
                    safeFire(() -> listener.onToolResult(call.getName(), result, elapsed), "onToolResult");
                }
            }, toolExecutor));
        }

        // ③ 全部完成（异常已在 executeTool 内部兜住，这里不会抛）
        if (!futures.isEmpty()) {
            java.util.concurrent.CompletableFuture
                    .allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                    .join();
        }

        return java.util.Arrays.asList(results);
    }

    /**
     * 安全触发事件回调
     *
     * <p><b>为什么必须包 try-catch</b>：SSE 的 emitter 在客户端断开后会抛
     * {@code IllegalStateException}。如果不用 catch 包住，一次「用户关页面」
     * 就能把整个 Agent 循环打挂——而那时候工具可能已经执行了一半。</p>
     */
    private void safeFire(Runnable action, String eventName) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[agent][事件推送失败 event={}（不影响循环）]", eventName, e);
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

        /** 任务计划步骤（W8-P16，P3）；未规划时为 null */
        private List<String> planSteps;

        /** 工具调用保护统计（W8-P16，P1）：调用次数/上限/被拒记录 */
        private java.util.Map<String, Object> guardSnapshot;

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
