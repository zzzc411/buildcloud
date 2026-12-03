package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * Agent 智能问答 Response VO（W8-P13）
 *
 * <p>比普通 RAG 的 {@link QaAskRespVO} 多暴露**工具调用全过程**——
 * 这是 Agent 与普通问答最本质的区别：能说清「AI 查了什么、查了几次、每次拿到什么」。</p>
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - Agent 智能问答 Response VO")
@Data
public class AgentAskRespVO {

    @Schema(description = "回答正文")
    private String content;

    @Schema(description = "会话编号")
    private Long sessionId;

    @Schema(description = "全链路追踪 ID（排查问题用）")
    private String traceId;

    @Schema(description = "循环迭代次数（1 表示没调工具直接答，2 表示调了一次工具）", example = "2")
    private Integer iterations;

    @Schema(description = "工具调用次数", example = "1")
    private Integer toolInvocations;

    @Schema(description = "工具调用明细")
    private List<ToolCallDetail> toolCalls;

    @Schema(description = "是否降级（达到迭代上限或异常兜底）", example = "false")
    private Boolean degraded;

    @Schema(description = "耗时（毫秒）", example = "1847")
    private Long latencyMs;

    @Schema(description = "总 token", example = "2341")
    private Integer totalTokens;

    @Schema(description = "系统提示词版本", example = "v1")
    private String promptVersion;

    @Schema(description = "上下文压缩级别（未压缩为 null）", example = "llm-summary")
    private String compressLevel;

    /**
     * 工具调用明细
     */
    @Schema(description = "工具调用明细")
    @Data
    public static class ToolCallDetail {
        @Schema(description = "工具名", example = "search_knowledge_base")
        private String toolName;

        @Schema(description = "模型传入的参数（JSON）", example = "{\"query\":\"灌注桩试件留置\"}")
        private String arguments;

        @Schema(description = "工具返回摘要（前 200 字）")
        private String result;

        @Schema(description = "本次工具耗时（毫秒）", example = "612")
        private Long elapsedMs;
    }
}
