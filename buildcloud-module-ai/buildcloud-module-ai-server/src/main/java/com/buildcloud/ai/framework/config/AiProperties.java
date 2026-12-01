package com.buildcloud.ai.framework.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 域配置（buildcloud.ai.*）
 *
 * <p>对应 spec D19：provider / model / base-url / timeout / retry 全部动态可配。
 * 一期用 Spring Boot 的 {@code @ConfigurationProperties} + Nacos 的 {@code refresh: true}
 * 承载——改 Nacos 配置后本 bean 会被刷新，无需重启（P4 验证这一点）。</p>
 *
 * <p><b>Key 永不进这里</b>（AGENTS R-1）：{@code api-key} 只从环境变量读，
 * 配置中心里只放占位符。</p>
 *
 * @author buildcloud
 */
@Component
@ConfigurationProperties(prefix = "buildcloud.ai")
@Data
public class AiProperties {

    private Chat chat = new Chat();
    private Embedding embedding = new Embedding();
    private Chunk chunk = new Chunk();
    private Retrieval retrieval = new Retrieval();
    private Memory memory = new Memory();
    private Cost cost = new Cost();
    private RateLimit rateLimit = new RateLimit();
    private Sse sse = new Sse();
    private VectorDatasource vectorDatasource = new VectorDatasource();
    private Rerank rerank = new Rerank();

    /** 对话模型配置 */
    @Data
    public static class Chat {
        private String provider = "deepseek";
        private String model = "deepseek-chat";
        private String baseUrl = "https://api.deepseek.com/v1";
        private String apiKey = "";
        private Double temperature = 0.3;
        private Integer maxTokens = 2048;
        private Integer timeoutSeconds = 120;
        private Integer maxRetries = 2;
        private Fallback fallback = new Fallback();
    }

    /** 备供应商（故障切换） */
    @Data
    public static class Fallback {
        private Boolean enabled = false;
        private String provider = "qwen";
        private String model = "qwen-plus";
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        private String apiKey = "";
        private Integer failureThreshold = 3;
        private Integer recoveryCheckSeconds = 60;
    }

    /** 向量模型配置 */
    @Data
    public static class Embedding {
        private String provider = "qwen";
        private String model = "qwen3.7-text-embedding-flash";
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        private String apiKey = "";
        private Integer dimension = 1024;
        private Integer batchSize = 10;
        private Integer timeoutSeconds = 30;
        private Integer maxRetries = 3;
    }

    /** 分块配置 */
    @Data
    public static class Chunk {
        private Integer size = 512;
        private Integer overlap = 64;
        private Integer minLength = 30;
    }

    /** 检索配置 */
    @Data
    public static class Retrieval {
        private Integer vectorTopK = 20;
        private Integer keywordTopK = 20;
        private Integer finalTopK = 5;
        private Double vectorWeight = 0.7;
        private Double keywordWeight = 0.3;
        private Double rejectThreshold = 0.35;
        private Boolean neighborExpand = true;
    }

    /** 会话记忆 */
    @Data
    public static class Memory {
        private Integer maxTurns = 5;
        private Integer ttlHours = 24;
        private Integer maxHistoryTokens = 1500;
    }

    /** 成本与预算 */
    @Data
    public static class Cost {
        private Double budgetCny = 50.0;
        private Double alertRatio = 0.8;
        private Double chatPricePer1k = 0.001;
        private Double embeddingPricePer1k = 0.000125;
    }

    /** 限流 */
    @Data
    public static class RateLimit {
        private Integer requestsPerMinute = 20;
        private Integer tokensPerMinute = 40000;
    }

    /** SSE */
    @Data
    public static class Sse {
        private Integer timeoutSeconds = 180;
        private Integer heartbeatSeconds = 15;
    }

    /**
     * 重排序配置（W8，plan-sp-rag-optimization E6）
     *
     * <p>为什么默认 enabled=false：rerank 会多一次网络往返（延迟 +200~500ms），
     * 是否值得必须用数据说话。默认关闭保证主链路不受影响，实验时显式开启。</p>
     */
    @Data
    public static class Rerank {
        private Boolean enabled = false;
        private String provider = "qwen";
        /** qwen3-rerank（单次 500 文档，单条 4000 token） */
        private String model = "qwen3-rerank";
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-api/v1";
        private String apiKey = "";
        private Integer timeoutSeconds = 30;
        /** 任务指令（RAG 问答场景用「检索能回答问题的段落」） */
        private String instruct = "Given a web search query, retrieve relevant passages that answer the query.";
    }

    /** PG 向量库数据源（由 AiVectorDataSourceFactory 读取） */
    @Data
    public static class VectorDatasource {
        private String url;
        private String username;
        private String password;
        private String driverClassName = "org.postgresql.Driver";
    }
}
