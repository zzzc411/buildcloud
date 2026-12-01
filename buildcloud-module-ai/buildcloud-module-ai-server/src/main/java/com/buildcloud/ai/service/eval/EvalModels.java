package com.buildcloud.ai.service.eval;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 评测用例与结果模型（W7-P5）
 *
 * @author buildcloud
 */
public class EvalModels {

    /**
     * 单条评测用例
     */
    @Data
    public static class EvalCase {
        /** 用例编号（便于在报告里引用） */
        private String id;
        /** 问题 */
        private String question;
        /**
         * 期望命中的关键词（**判对的主判据**）
         *
         * <p>为什么用关键词而不是全文匹配：LLM 每次措辞不同，要求逐字命中不现实。
         * 但「关键信息是否说到」是可以判定的——比如问「要核验哪些文件」，
         * 答案里必须出现「合格证」「检验报告」这类词，缺一个就算答不全。</p>
         *
         * <p>判定规则：**全部命中**才算对（AND 语义），可选配 {@code minKeywordHits} 放宽。</p>
         */
        private List<String> expectedKeywords = new ArrayList<>();
        /** 期望被拒答（无关问题） */
        private boolean expectRejected;
        /** 用例来源说明（哪份文档的哪一条） */
        private String sourceNote;
    }

    /**
     * 单条评测结果
     */
    @Data
    public static class EvalResult {
        private String caseId;
        private String question;
        private boolean passed;
        /** 失败原因（判分细节，便于调参时定位） */
        private String failReason;
        /** 实际回答 */
        private String answer;
        /** 是否拒答 */
        private boolean rejected;
        /** 命中的关键词 */
        private List<String> hitKeywords = new ArrayList<>();
        /** 遗漏的关键词 */
        private List<String> missedKeywords = new ArrayList<>();
        /** 引用数量 */
        private int refCount;
        /** 检索最高分 */
        private double topScore;
        private int promptTokens;
        private int completionTokens;
        private long latencyMs;
    }

    /**
     * 一次评测的汇总
     */
    @Data
    public static class EvalReport {
        /** 实验批次号（写入 bc_ai_experiment.batch_no） */
        private String batchNo;
        /** 本次评测的配置快照（用于对比不同参数下的效果） */
        private EvalConfig config;
        private int totalCases;
        private int passedCases;
        /** 答对率（passed / total） */
        private double accuracy;
        private List<EvalResult> results = new ArrayList<>();
        /** 总 token 消耗（成本核算） */
        private int totalPromptTokens;
        private int totalCompletionTokens;
        /** 总耗时（毫秒） */
        private long totalLatencyMs;
        /** 平均单条耗时 */
        private long avgLatencyMs;

        public int totalTokens() {
            return totalPromptTokens + totalCompletionTokens;
        }
    }

    /**
     * 评测配置快照（**这是调参对比的核心**：不同配置跑同一套题，比较答对率）
     */
    @Data
    public static class EvalConfig {
        private String embeddingModel;
        private int embeddingDimension;
        private int chunkSize;
        private int chunkOverlap;
        private int vectorTopK;
        private int keywordTopK;
        private int finalTopK;
        private double vectorWeight;
        private double keywordWeight;
        private double rejectThreshold;
        private boolean neighborExpand;
        private String chatModel;

        /** 生成一行可读的配置摘要（日志与报告都用） */
        public String summary() {
            return String.format(
                    "embed=%s/%dd chunk=%d+%d topK=%d/%d/%d w=%.1f:%.1f reject=%.2f neighbor=%s chat=%s",
                    embeddingModel, embeddingDimension, chunkSize, chunkOverlap,
                    vectorTopK, keywordTopK, finalTopK, vectorWeight, keywordWeight,
                    rejectThreshold, neighborExpand, chatModel);
        }
    }
}
