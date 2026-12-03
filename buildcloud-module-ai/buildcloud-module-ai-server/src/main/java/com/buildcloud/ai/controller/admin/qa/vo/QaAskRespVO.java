package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * RAG 回答响应
 *
 * <p>为什么不直接返回 {@code QaAnswer}：</p>
 * <ul>
 *   <li>{@code QaAnswer} 是 service 层对象，内含 {@code RetrievalResult} 等内部结构，
 *       直接暴露会把「内部实现」变成「对外契约」，以后改检索策略就得改前端；</li>
 *   <li>本 VO 只暴露前端真正需要的字段（答案、拒答、引用、耗时），
 *       并额外给出「检索概要」供演示时展示 RAG 过程。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - RAG 回答 Response VO")
@Data
public class QaAskRespVO {

    @Schema(description = "会话编号（多轮对话用，后续提问带上它）", example = "1")
    private Long sessionId;

    @Schema(description = "回答正文（含 [1][2] 形式的引用编号）", example = "混凝土浇筑后应在 12 小时内开始养护 [1]。")
    private String content;

    @Schema(description = "是否拒答", example = "false")
    private Boolean rejected;

    @Schema(description = "拒答原因", example = "知识库中未找到相关内容")
    private String rejectReason;

    @Schema(description = "引用列表")
    private List<Reference> references;

    @Schema(description = "检索概要（演示 RAG 过程用）")
    private RetrievalSummary retrieval;

    @Schema(description = "耗时（毫秒）", example = "1066")
    private Long latencyMs;

    @Schema(description = "总 token 消耗", example = "832")
    private Integer totalTokens;

    @Schema(description = "使用的模型", example = "qwen-flash")
    private String model;

    /**
     * 引用项
     */
    @Schema(description = "引用项")
    @Data
    public static class Reference {
        @Schema(description = "引用编号（1 起，对应回答里的 [n]）", example = "1")
        private Integer index;
        @Schema(description = "chunk 编号")
        private Long chunkId;
        @Schema(description = "文档编号")
        private Long docId;
        @Schema(description = "块序号")
        private Integer chunkIndex;
        @Schema(description = "相关度分数", example = "0.7421")
        private Double score;
        @Schema(description = "内容摘要（前 80 字）")
        private String snippet;
    }

    /**
     * 检索概要
     *
     * <p>把这些暴露出来是**有意为之**：RAG 的黑盒属性是最大的沟通障碍，
     * 演示时让用户看到「召回了什么、分数多少、送入了几块」，
     * 比只给一个答案更有说服力。</p>
     */
    @Schema(description = "检索概要")
    @Data
    public static class RetrievalSummary {
        @Schema(description = "召回候选数", example = "15")
        private Integer candidateCount;
        @Schema(description = "最终送入 LLM 的块数", example = "4")
        private Integer usedCount;
        @Schema(description = "最高相关度", example = "0.7421")
        private Double topScore;
        @Schema(description = "是否触发拒答阈值", example = "false")
        private Boolean belowThreshold;
        @Schema(description = "检索耗时（毫秒）", example = "27")
        private Long retrievalMs;
    }
}
