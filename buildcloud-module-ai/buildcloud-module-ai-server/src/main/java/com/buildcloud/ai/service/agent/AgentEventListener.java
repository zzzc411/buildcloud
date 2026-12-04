package com.buildcloud.ai.service.agent;

/**
 * Agent 执行事件监听器（W8-P16，P4）
 *
 * <h3>为什么需要它</h3>
 * <p>SSE 流式必须让用户看到「AI 正在干什么」——否则只是把最终答案一次性推过去，
 * 和普通请求没区别，还要多一套 SSE 基础设施。</p>
 *
 * <p>本接口把循环的各个阶段暴露成事件：</p>
 * <pre>
 *   onPlan         → 生成了任务计划
 *   onToolStart    → 开始调用某工具
 *   onToolResult   → 工具返回
 *   onNeedConfirm  → 遇到高危操作，需要人工确认
 *   onDelta        → 最终答案的增量文本
 *   onComplete     → 全部结束
 *   onError        → 异常
 * </pre>
 *
 * <p><b>为什么用回调而不是直接返回 SSE</b>：循环层不该依赖 Web 层。
 * 回调让同一个循环既能被 HTTP 同步调用（忽略事件），也能被 SSE 驱动（转发事件）。</p>
 *
 * @author buildcloud
 */
public interface AgentEventListener {

    /** 生成了任务计划 */
    default void onPlan(java.util.List<String> steps) {
    }

    /** 开始调用工具 */
    default void onToolStart(String toolName, String arguments) {
    }

    /** 工具返回 */
    default void onToolResult(String toolName, String result, long elapsedMs) {
    }

    /** 需要人工确认（SSE 场景下推 confirm 事件） */
    default void onNeedConfirm(String confirmationId, String toolName,
                               String arguments, String message) {
    }

    /** 最终答案的增量文本 */
    default void onDelta(String delta) {
    }

    /** 结束 */
    default void onComplete(AgentLoopService.AgentResult result) {
    }

    /** 异常 */
    default void onError(String message) {
    }
}
