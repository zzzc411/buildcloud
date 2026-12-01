package com.buildcloud.ai.service.embedding;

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
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 千问向量化实现（阿里云百炼 OpenAI 兼容接口）
 *
 * <h3>选型：qwen3.7-text-embedding-flash</h3>
 * <table>
 *   <tr><th>项</th><th>值</th></tr>
 *   <tr><td>维度</td><td>1024（默认，也是最高档——flash 不支持 2048）</td></tr>
 *   <tr><td>单价</td><td>0.000125 元/千 token（text-embedding-v4 的 1/4）</td></tr>
 *   <tr><td>免费额度</td><td>100 万 token（开通后 90 天内）</td></tr>
 *   <tr><td>单次上限</td><td><b>20 行</b>（超过报错，必须加分批）</td></tr>
 *   <tr><td>单行上限</td><td>128,000 token</td></tr>
 * </table>
 *
 * <h3>调用协议要点（读官方文档确认，不猜）</h3>
 * <pre>
 *   POST {base-url}/embeddings
 *   Authorization: Bearer {api-key}
 *   { "model": "qwen3.7-text-embedding-flash",
 *     "input": ["文本1", "文本2"],          // 也支持字符串（单条）
 *     "encoding_format": "float" }
 *   响应：{ "data": [ { "embedding": [...], "index": 0 }, ... ], "usage": {...} }
 * </pre>
 *
 * <p><b>关键：必须按 {@code index} 排序，不能相信数组顺序</b>。OpenAI 兼容接口的
 * {@code data} 数组理论上保序，但生产环境见过乱序返回（异步批处理实现不同）。
 * 索引错位会导致「A 的内容配上 B 的向量」，是最难排查的一类数据污染——这里按 index 重排兜底。</p>
 *
 * <h3>为什么用 OkHttp 而不是 RestTemplate/WebClient</h3>
 * <ul>
 *   <li>基座已带 OkHttp（feign-okhttp 传递），不算新增依赖；</li>
 *   <li>超时控制直观（connect/read/write 分别设）；</li>
 *   <li>后续 P3 的 SSE 流式输出复用同一个 OkHttpClient。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "buildcloud.ai.embedding", name = "provider",
        havingValue = "qwen", matchIfMissing = false)
public class QwenEmbeddingService implements EmbeddingService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /**
     * 百炼 embedding 接口单次最多 20 行（官方文档明确，超过直接报 400）
     */
    private static final int QWEN_BATCH_LIMIT = 20;

    private final AiProperties.Embedding properties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public QwenEmbeddingService(AiProperties aiProperties, ObjectMapper objectMapper) {
        this.properties = aiProperties.getEmbedding();
        this.objectMapper = objectMapper;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(properties.getTimeoutSeconds(), TimeUnit.SECONDS)
                .writeTimeout(Duration.ofSeconds(30))
                // 不跟随重定向：端点配错时应立刻暴露，而不是被 302 带走
                .followRedirects(false)
                .build();
        log.info("[QwenEmbeddingService][已启用] model={} baseUrl={} dimension={} apiKeyConfigured={}",
                properties.getModel(), properties.getBaseUrl(), properties.getDimension(),
                properties.getApiKey() != null && !properties.getApiKey().isBlank());
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            throw new IllegalArgumentException("embedBatch 入参不能为空");
        }
        if (texts.size() > QWEN_BATCH_LIMIT) {
            // 明确拒绝而不是内部悄悄再分批：调用方（DocumentVectorizeService）负责分批，
            // 这样"批大小"这个参数在一处可控，便于选型实验时调整
            throw new IllegalArgumentException("qwen embedding 单批最多 " + QWEN_BATCH_LIMIT
                    + " 条，实际 " + texts.size() + " 条，请调用方分批");
        }
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    "未配置 DASHSCOPE_API_KEY。请在环境变量或 application-local.yaml 中注入后重试；"
                            + "本地管道验证可设 buildcloud.ai.embedding.provider=mock 走 mock 实现");
        }

        String url = trimTrailingSlash(properties.getBaseUrl()) + "/embeddings";
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", properties.getModel());
        ArrayNode inputArray = payload.putArray("input");
        texts.forEach(inputArray::add);
        // 明确要 float 数组（不传会得到 base64，多一步解码）
        payload.put("encoding_format", "float");
        // 显式指定维度：flash 支持 1024/768/512/256，必须与 PG 表 vector(N) 对齐
        payload.put("dimensions", properties.getDimension());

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
                // 认证失败/额度用尽/模型名错都在这里暴露，错误信息带上响应体便于定位
                throw new IllegalStateException("embedding 调用失败 http=" + response.code()
                        + " body=" + truncate(body, 800));
            }
            List<float[]> vectors = parseResponse(body, texts.size());
            log.info("[embedBatch][完成] model={} count={} elapsed={}ms",
                    properties.getModel(), texts.size(), System.currentTimeMillis() - start);
            return vectors;
        } catch (IOException e) {
            throw new IllegalStateException("embedding 网络异常: " + e.getMessage(), e);
        }
    }

    /**
     * 解析响应并按 {@code index} 重排（防乱序）
     */
    private List<float[]> parseResponse(String body, int expectedCount) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode data = root.get("data");
            if (data == null || !data.isArray()) {
                throw new IllegalStateException("embedding 响应缺少 data 字段: " + truncate(body, 500));
            }
            if (data.size() != expectedCount) {
                throw new IllegalStateException("embedding 返回条数不符：期望 " + expectedCount
                        + " 实际 " + data.size());
            }
            // 按 index 放到正确位置
            float[][] ordered = new float[expectedCount][];
            for (JsonNode item : data) {
                int index = item.has("index") ? item.get("index").asInt() : -1;
                JsonNode embedding = item.get("embedding");
                if (embedding == null || !embedding.isArray()) {
                    throw new IllegalStateException("embedding 条目缺少 embedding 字段");
                }
                float[] vector = new float[embedding.size()];
                for (int i = 0; i < vector.length; i++) {
                    vector[i] = (float) embedding.get(i).asDouble();
                }
                if (vector.length != properties.getDimension()) {
                    throw new IllegalStateException("embedding 维度不符：配置 "
                            + properties.getDimension() + " 实际 " + vector.length
                            + "（维度必须与 PG 表 vector(N) 一致）");
                }
                if (index >= 0 && index < expectedCount) {
                    ordered[index] = vector;
                } else {
                    throw new IllegalStateException("embedding 返回的 index 非法: " + index);
                }
            }
            for (int i = 0; i < ordered.length; i++) {
                if (ordered[i] == null) {
                    throw new IllegalStateException("embedding 返回缺少 index=" + i + " 的向量");
                }
            }
            List<float[]> result = new ArrayList<>(expectedCount);
            for (float[] v : ordered) {
                result.add(v);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("embedding 响应解析失败: " + e.getMessage(), e);
        }
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    @Override
    public int dimension() {
        return properties.getDimension();
    }

    @Override
    public String modelName() {
        return properties.getModel();
    }

    @Override
    public int batchLimit() {
        return QWEN_BATCH_LIMIT;
    }
}
