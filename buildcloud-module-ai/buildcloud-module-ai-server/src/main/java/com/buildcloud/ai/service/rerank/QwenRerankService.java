package com.buildcloud.ai.service.rerank;

import com.buildcloud.ai.framework.config.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 重排序服务（qwen3-rerank，W8 plan-sp-rag-optimization E6）
 *
 * <h3>为什么需要 rerank</h3>
 * <p>当前基线 **Precision@4 只有 27.86%**——送到 LLM 的 4 个块里平均只有 1.1 个相关。
 * 这不是「召回不够」（Recall 88.57% 已经不错），而是**排序不够准**：
 * 召回了 15 个候选，但前 4 个里混进了大量噪声。</p>
 *
 * <p>rerank 的作用：把「召回」与「排序」解耦——</p>
 * <pre>
 *   召回（embedding topK=15，快、粗）  →  rerank（精排 top15→top4，慢、准）  →  LLM
 * </pre>
 *
 * <h3>为什么 rerank 比 embedding 更准</h3>
 * <table>
 *   <tr><th>阶段</th><th>计算方式</th><th>精度</th></tr>
 *   <tr><td>embedding 检索</td><td>Query 与 Doc <b>各自</b>编码成向量，再算余弦</td>
 *       <td>中（双塔模型，无交叉交互）</td></tr>
 *   <tr><td><b>rerank</b></td><td>Query 与 Doc <b>拼在一起</b>输入模型（交叉编码）</td>
 *       <td><b>高</b>（能看到 query 与 doc 的细粒度匹配）</td></tr>
 * </table>
 * <p>这就是「双塔 vs 交叉编码」的区别——rerank 慢是因为要对每个候选各跑一次模型。</p>
 *
 * <h3>选型：qwen3-rerank</h3>
 * <ul>
 *   <li>百炼官方，支持 <b>OpenAI 兼容接口</b>（{@code /compatible-api/v1/reranks}）；</li>
 *   <li>单次最多 500 文档、单条 4000 token——本项目 topK=15 完全够；</li>
 *   <li>支持 {@code instruct} 参数区分任务类型（问答检索 vs 语义相似度），RAG 用前者。</li>
 * </ul>
 *
 * <h3>成本</h3>
 * <p>rerank 比 chat 便宜得多（约 0.0005 元/千 token）。15 个候选 × 40 题 ≈ 每次约 600 token，
 * 40 题共约 24k token ≈ ¥0.012。<b>但要付延迟</b>——多一次网络往返。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "buildcloud.ai.rerank", name = "enabled",
        havingValue = "true", matchIfMissing = false)
public class QwenRerankService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** 问答检索任务的指令（官方推荐值） */
    public static final String INSTRUCT_QA =
            "Given a web search query, retrieve relevant passages that answer the query.";

    private final AiProperties.Rerank properties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public QwenRerankService(AiProperties aiProperties, ObjectMapper objectMapper) {
        this.properties = aiProperties.getRerank();
        this.objectMapper = objectMapper;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(properties.getTimeoutSeconds(), TimeUnit.SECONDS)
                .writeTimeout(Duration.ofSeconds(30))
                .build();
        log.info("[QwenRerankService][已启用] model={} baseUrl={}", properties.getModel(), properties.getBaseUrl());
    }

    /**
     * 重排序
     *
     * @param query     用户问题
     * @param documents 候选文档（按召回顺序）
     * @param topN      返回条数
     * @return 重排后的结果（按 relevance_score 降序）
     */
    public List<RerankHit> rerank(String query, List<String> documents, int topN) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new IllegalStateException("未配置 DASHSCOPE_API_KEY（rerank 需要）");
        }

        String url = trimTrailingSlash(properties.getBaseUrl()) + "/reranks";

        // OpenAI 兼容接口是**扁平结构**（query/documents/top_n 与 model 同级）
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", properties.getModel());
        payload.put("query", query);
        ArrayNode docsArray = payload.putArray("documents");
        documents.forEach(docsArray::add);
        payload.put("top_n", Math.min(topN, documents.size()));
        // 只取分数，不回传原文（减少传输；原文本地已有）
        payload.put("return_documents", false);
        if (properties.getInstruct() != null && !properties.getInstruct().isBlank()) {
            payload.put("instruct", properties.getInstruct());
        }

        Request request = new Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer " + properties.getApiKey())
                .addHeader("Content-Type", "application/json")
                .post(RequestBody.create(payload.toString(), JSON))
                .build();

        long start = System.currentTimeMillis();
        try (Response response = httpClient.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("rerank 调用失败 http=" + response.code()
                        + " body=" + truncate(body, 600));
            }
            List<RerankHit> hits = parse(body, documents);
            log.debug("[rerank][完成] query={} candidates={} topN={} elapsed={}ms",
                    abbreviate(query), documents.size(), topN, System.currentTimeMillis() - start);
            return hits;
        } catch (IOException e) {
            throw new IllegalStateException("rerank 网络异常: " + e.getMessage(), e);
        }
    }

    /**
     * 解析响应
     *
     * <p>关键：{@code index} 是**候选文档列表里的原始下标**，必须按它回查原文，
     * 不能假设返回顺序与请求顺序一致。</p>
     */
    private List<RerankHit> parse(String body, List<String> documents) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode results = root.has("results") ? root.get("results") : root.path("output").path("results");
            if (results == null || !results.isArray()) {
                throw new IllegalStateException("rerank 响应缺少 results: " + truncate(body, 400));
            }
            List<RerankHit> hits = new ArrayList<>();
            for (JsonNode item : results) {
                int index = item.path("index").asInt(-1);
                double score = item.path("relevance_score").asDouble(0);
                if (index < 0 || index >= documents.size()) {
                    continue;
                }
                RerankHit hit = new RerankHit();
                hit.setIndex(index);
                hit.setScore(score);
                hit.setContent(documents.get(index));
                hits.add(hit);
            }
            hits.sort(Comparator.comparingDouble(RerankHit::getScore).reversed());
            return hits;
        } catch (IOException e) {
            throw new IllegalStateException("rerank 响应解析失败: " + e.getMessage(), e);
        }
    }

    private static String trimTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "...");
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 30 ? s : s.substring(0, 30) + "...");
    }

    public String modelName() {
        return properties.getModel();
    }

    /**
     * 重排结果
     */
    @lombok.Data
    public static class RerankHit {
        /** 在原候选列表中的下标 */
        private Integer index;
        /** 相关性分数（0~1） */
        private Double score;
        /** 文档原文 */
        private String content;
    }
}
