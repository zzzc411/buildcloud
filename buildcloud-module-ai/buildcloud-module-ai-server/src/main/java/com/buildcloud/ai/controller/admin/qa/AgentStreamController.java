package com.buildcloud.ai.controller.admin.qa;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.ai.controller.admin.qa.vo.QaAskReqVO;
import com.buildcloud.ai.service.agent.AgentEventListener;
import com.buildcloud.ai.service.agent.AgentLoopService;
import com.buildcloud.ai.service.agent.ConfirmationManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * Agent SSE 流式接口（W8-P16，P4）
 *
 * <h3>为什么 SSE 而不是 WebSocket</h3>
 * <table border="1">
 *   <tr><th>协议</th><th>适用</th><th>本项目选择</th></tr>
 *   <tr><td>WebSocket</td><td>双向实时（聊天室、协同编辑）</td><td>❌ 过重</td></tr>
 *   <tr><td><b>SSE</b></td><td><b>服务端单向推送</b>（AI 流式输出）</td><td>✅ 天然匹配</td></tr>
 * </table>
 * <p>Agent 场景是「服务端一路推事件下来，客户端只发一次请求」，SSE 的 HTTP 语义正好；
 * 而且 SSE 自带断线重连，比 WebSocket 简单得多。</p>
 *
 * <h3>事件协议</h3>
 * <pre>
 * event: plan         data: {"steps":["1. ...","2. ..."]}
 * event: tool_start   data: {"toolName":"query_project","arguments":"{...}"}
 * event: tool_result  data: {"toolName":"...","result":"...","elapsedMs":123}
 * event: confirm      data: {"confirmationId":"...","toolName":"...","message":"..."}
 * event: delta        data: {"text":"..."}
 * event: done         data: {"traceId":"...","iterations":2,"totalTokens":1234}
 * event: error        data: {"message":"..."}
 * </pre>
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - Agent 流式问答")
@RestController
@RequestMapping("/buildcloud-ai/qa")
@Slf4j
public class AgentStreamController {

    private static final Long TENANT_ID = 1L;
    /** JSON 序列化（事件数据不带复杂类型，用共享 mapper 即可） */
    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();
    /** SSE 超时（毫秒）——高危确认最长等 120s，这里给到 5 分钟 */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    /** Agent 执行线程池（与工具池分开：执行的是整条循环，不是单个工具） */
    private static final ExecutorService agentExecutor =
            Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "agent-sse-exec");
                t.setDaemon(true);
                return t;
            });

    @Resource
    private AgentLoopService agentLoopService;

    @Resource
    private ConfirmationManager confirmationManager;

    /**
     * Agent 流式问答
     *
     * <p>浏览器端用 {@code fetch + ReadableStream} 读，不能用 EventSource（它不支持 POST）。</p>
     */
    @PostMapping(value = "/agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Agent 流式问答", description = "SSE 推送计划/工具调用/增量文本/确认请求")
    public SseEmitter agentStream(@Valid @RequestBody QaAskReqVO reqVO) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        String traceIdForLog = java.util.UUID.randomUUID().toString().substring(0, 8);

        // 客户端断开的兜底：避免线程池里的任务还在往已关闭的 emitter 写
        emitter.onTimeout(() -> log.warn("[sse][超时关闭 trace={}]", traceIdForLog));
        emitter.onError(e -> log.warn("[sse][连接异常 trace={}]", traceIdForLog, e));
        emitter.onCompletion(() -> log.info("[sse][连接关闭 trace={}]", traceIdForLog));

        agentExecutor.submit(() -> {
            try {
                AgentLoopService.AgentResult result = agentLoopService.run(
                        reqVO.getQuestion(), TENANT_ID, 0L, reqVO.getSessionId(),
                        new SseListener(emitter, traceIdForLog));
                // onComplete 已在 listener 里推过，这里只确保连接关闭
                emitter.complete();
                log.info("[sse][完成 trace={} 迭代={} 工具={}]", traceIdForLog,
                        result == null ? -1 : result.getIterations(),
                        result == null ? -1 : result.getToolInvocations());
            } catch (Exception e) {
                log.error("[sse][执行异常 trace={}]", traceIdForLog, e);
                try {
                    sendEvent(emitter, "error", Map.of("message", "处理异常：" + e.getMessage()));
                } catch (Exception ignored) {
                    // 已断开
                }
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    /**
     * 提交高危操作确认结果
     *
     * <p>前端收到 {@code confirm} 事件后弹窗，用户点「批准/拒绝」调这个接口。</p>
     */
    @PostMapping("/agent/confirm")
    @Operation(summary = "提交高危操作确认", description = "批准或拒绝 Agent 发起的高危操作")
    public CommonResult<Boolean> submitConfirmation(
            @RequestParam("confirmationId") String confirmationId,
            @RequestParam("approved") Boolean approved) {
        boolean ok = confirmationManager.submit(confirmationId, Boolean.TRUE.equals(approved));
        log.info("[confirm][提交结果 id={} approved={} 找到={}]", confirmationId, approved, ok);
        return success(ok);
    }

    // ============================================================ 内部

    /**
     * 把 Agent 事件翻译成 SSE 事件
     */
    private class SseListener implements AgentEventListener {
        private final SseEmitter emitter;
        private final String logTag;

        SseListener(SseEmitter emitter, String logTag) {
            this.emitter = emitter;
            this.logTag = logTag;
        }

        @Override
        public void onPlan(java.util.List<String> steps) {
            send("plan", Map.of("steps", steps));
        }

        @Override
        public void onToolStart(String toolName, String arguments) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("toolName", toolName);
            m.put("arguments", arguments);
            send("tool_start", m);
        }

        @Override
        public void onToolResult(String toolName, String result, long elapsedMs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("toolName", toolName);
            // 结果可能很长，SSE 里只推摘要（完整结果在 done 事件里）
            m.put("result", result == null ? "" :
                    (result.length() > 300 ? result.substring(0, 300) + "..." : result));
            m.put("elapsedMs", elapsedMs);
            send("tool_result", m);
        }

        @Override
        public void onNeedConfirm(String confirmationId, String toolName,
                                  String arguments, String message) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("confirmationId", confirmationId);
            m.put("toolName", toolName);
            m.put("arguments", arguments);
            m.put("message", message);
            send("confirm", m);
        }

        @Override
        public void onComplete(AgentLoopService.AgentResult result) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("content", result.getContent());
            m.put("traceId", result.getTraceId());
            m.put("iterations", result.getIterations());
            m.put("toolInvocations", result.getToolInvocations());
            m.put("totalTokens", result.totalTokens());
            m.put("latencyMs", result.getLatencyMs());
            m.put("degraded", result.isDegraded());
            m.put("promptVersion", result.getPromptVersion());
            m.put("planSteps", result.getPlanSteps());
            m.put("guardSnapshot", result.getGuardSnapshot());
            send("done", m);
        }

        @Override
        public void onError(String message) {
            send("error", Map.of("message", message));
        }

        private void send(String event, Object data) {
            try {
                sendEvent(emitter, event, data);
            } catch (Exception e) {
                log.warn("[sse][推送失败 trace={} event={}（客户端可能已断开）]", logTag, event);
            }
        }
    }

    /** 统一的事件发送（JSON 序列化） */
    private static void sendEvent(SseEmitter emitter, String event, Object data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(event)
                .data(OBJECT_MAPPER.writeValueAsString(data), MediaType.TEXT_PLAIN));
    }
}
