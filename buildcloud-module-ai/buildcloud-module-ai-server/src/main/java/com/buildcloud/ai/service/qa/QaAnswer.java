package com.buildcloud.ai.service.qa;

import com.buildcloud.ai.service.retrieval.HybridRetriever;
import lombok.Data;

import java.util.List;

/**
 * 问答结果（非流式）
 *
 * @author buildcloud
 */
@Data
public class QaAnswer {

    /** 回答正文 */
    private String content;

    /** 是否拒答（检索相关度不足或资料不含答案） */
    private Boolean rejected;

    /** 拒答原因（便于统计拒答率与调阈值） */
    private String rejectReason;

    /** 引用列表（与回答里的 [1][2] 编号对应） */
    private List<Reference> references;

    /** 检索详情（调试与观测用） */
    private HybridRetriever.RetrievalResult retrieval;

    private Integer promptTokens;

    private Integer completionTokens;

    private Long latencyMs;

    private String model;

    public int totalTokens() {
        return (promptTokens == null ? 0 : promptTokens)
                + (completionTokens == null ? 0 : completionTokens);
    }

    /**
     * 引用项
     */
    @Data
    public static class Reference {
        /** 引用编号（1 起，对应提示词里的 [n]） */
        private Integer index;
        /** chunk 编号（前端据此查详情/跳转原文） */
        private Long chunkId;
        /** 文档编号 */
        private Long docId;
        /** 块序号 */
        private Integer chunkIndex;
        /** 融合分数（展示「相关度」） */
        private Double score;
        /** 内容摘要（前 80 字） */
        private String snippet;
    }
}
