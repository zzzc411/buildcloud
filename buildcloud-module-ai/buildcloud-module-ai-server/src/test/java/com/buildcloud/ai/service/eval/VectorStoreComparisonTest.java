package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 【E7】向量库对比：pgvector vs Qdrant（W8，plan-sp-rag-optimization）
 *
 * <h3>要回答的问题</h3>
 * <p>「为什么选 pgvector 而不是 Qdrant？」——这是面试高频追问，需要用数据回答。</p>
 *
 * <h3>实验设计</h3>
 * <p><b>同一份数据、同一套向量、同一组查询</b>，只换向量库：</p>
 * <table>
 *   <tr><th>维度</th><th>pgvector</th><th>Qdrant</th></tr>
 *   <tr><td>部署</td><td>PG 扩展（复用已有 PG）</td><td>独立服务（单容器）</td></tr>
 *   <tr><td>索引</td><td>HNSW（pgvector 0.8.7）</td><td>HNSW（Rust 实现）</td></tr>
 *   <tr><td>接口</td><td SQL（{@code <=>} 算子）</td><td>REST/gRPC</td></tr>
 *   <tr><td>过滤</td><td>SQL WHERE</td><td>payload filter</td></tr>
 *   <tr><td>事务</td><td><b>与业务数据同库同事务</b></td><td>跨系统，需补偿</td></tr>
 * </table>
 *
 * <h3>衡量指标</h3>
 * <ul>
 *   <li><b>召回质量</b>：Recall / MRR（同一批 topK 结果的相关性）</li>
 *   <li><b>延迟</b>：单次查询 P50</li>
 *   <li><b>资源</b>：内存占用（Docker stats）</li>
 *   <li><b>索引构建时间</b></li>
 * </ul>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class VectorStoreComparisonTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private ExperimentRecorder recorder;
    private AiProperties props;
    private ObjectMapper mapper;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_986_001L;
    private static final String QDRANT_URL = "http://127.0.0.1:6333";
    private static final String COLLECTION = "bc_ai_chunk_test";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();
    private final Map<String, float[]> queryVecCache = new LinkedHashMap<>();

    @BeforeEach
    public void setUp() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");
        // Qdrant 必须可用
        Assumptions.assumeTrue(isQdrantUp(), "跳过：Qdrant 未运行（docker run -d -p 6333:6333 qdrant/qdrant）");

        props = new AiProperties();
        props.getEmbedding().setProvider("qwen");
        props.getEmbedding().setModel("qwen3.7-text-embedding-flash");
        props.getEmbedding().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getEmbedding().setApiKey(apiKey);
        props.getEmbedding().setDimension(1024);
        props.getEmbedding().setBatchSize(10);
        props.getRetrieval().setFinalTopK(4);

        mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);
    }

    @Test
    @DisplayName("【E7】pgvector vs Qdrant：召回/延迟/构建时间对比")
    public void testVectorStoreComparison() throws Exception {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();
        int topK = 15;
        int finalK = props.getRetrieval().getFinalTopK();

        // ========== ① 准备数据（向量只算一次，两边共用）==========
        StructuredChunker chunker = new StructuredChunker(100, 1200, 30, true);
        StructuredChunker.SplitResult split = chunker.split(EvalKnowledgeBaseV2.content());
        List<String> childTexts = split.getChildren().stream()
                .map(StructuredChunker.Chunk::getContent).toList();

        List<float[]> allVectors = new ArrayList<>();
        for (int i = 0; i < childTexts.size(); i += 10) {
            List<String> batch = childTexts.subList(i, Math.min(i + 10, childTexts.size()));
            allVectors.addAll(embeddingService.embedBatch(batch));
        }
        System.out.printf("%n[准备] %d chunk，向量维度 %d%n", childTexts.size(), allVectors.get(0).length);

        // ========== ② 构建 pgvector ==========
        long pgBuildStart = System.currentTimeMillis();
        chunkRepository.deleteByDocId(DOC_ID, TENANT);
        List<VectorChunkRepository.ChunkRow> rows = new ArrayList<>();
        long idSeq = System.currentTimeMillis();
        for (int i = 0; i < childTexts.size(); i++) {
            rows.add(VectorChunkRepository.ChunkRow.builder()
                    .id(++idSeq).docId(DOC_ID).chunkIndex(i)
                    .content(childTexts.get(i)).embedding(allVectors.get(i))
                    .charCount(childTexts.get(i).length())
                    .tokenEstimate((int) Math.ceil(childTexts.get(i).length() * 1.2))
                    .metadata("{}").tenantId(TENANT).build());
        }
        chunkRepository.replaceChunks(DOC_ID, rows, TENANT);
        long pgBuildMs = System.currentTimeMillis() - pgBuildStart;

        // ========== ③ 构建 Qdrant ==========
        long qdBuildStart = System.currentTimeMillis();
        rebuildQdrant(childTexts, allVectors, idSeq - childTexts.size());
        long qdBuildMs = System.currentTimeMillis() - qdBuildStart;

        // ========== ④ 查询对比 ==========
        List<RetrievalMetrics.CaseMetrics> pgMetrics = new ArrayList<>();
        List<RetrievalMetrics.CaseMetrics> qdMetrics = new ArrayList<>();
        long pgLatencySum = 0;
        long qdLatencySum = 0;

        for (EvalModels.EvalCase c : cases) {
            float[] vec = getQueryVector(c.getQuestion());

            // pgvector
            long t0 = System.currentTimeMillis();
            List<VectorChunkRepository.SearchHit> pgHits =
                    chunkRepository.searchByVector(vec, topK, TENANT, List.of(DOC_ID));
            pgLatencySum += System.currentTimeMillis() - t0;
            pgMetrics.add(RetrievalMetrics.computeCase(
                    pgHits.stream().limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList(),
                    c.getExpectedKeywords(), finalK));

            // Qdrant
            long t1 = System.currentTimeMillis();
            List<String> qdContents = searchQdrant(vec, topK, finalK);
            qdLatencySum += System.currentTimeMillis() - t1;
            qdMetrics.add(RetrievalMetrics.computeCase(qdContents, c.getExpectedKeywords(), finalK));
        }

        var pgAgg = RetrievalMetrics.aggregate(pgMetrics, finalK);
        var qdAgg = RetrievalMetrics.aggregate(qdMetrics, finalK);
        long pgAvg = pgLatencySum / Math.max(cases.size(), 1);
        long qdAvg = qdLatencySum / Math.max(cases.size(), 1);

        // ========== ⑤ 输出对比 ==========
        System.out.println("\n========== E7 向量库对比 ==========");
        System.out.printf("%-14s %10s %10s %10s %12s %12s%n",
                "向量库", "Recall", "Hit@4", "MRR", "Precision@4", "查询P50");
        System.out.println("-".repeat(76));
        System.out.printf("%-14s %9.2f%% %9.2f%% %10.4f %11.2f%% %9dms%n",
                "pgvector", pgAgg.getRecall() * 100, pgAgg.getHit() * 100,
                pgAgg.getMrr(), pgAgg.getPrecision() * 100, pgAvg);
        System.out.printf("%-14s %9.2f%% %9.2f%% %10.4f %11.2f%% %9dms%n",
                "Qdrant", qdAgg.getRecall() * 100, qdAgg.getHit() * 100,
                qdAgg.getMrr(), qdAgg.getPrecision() * 100, qdAvg);

        System.out.println("\n---------- 其他维度 ----------");
        System.out.printf("索引构建: pgvector %dms vs Qdrant %dms%n", pgBuildMs, qdBuildMs);
        String memInfo = getContainerMemory();
        System.out.printf("内存占用: %s%n", memInfo);
        System.out.printf("部署复杂度: pgvector = 复用现有 PG（+0 容器）；Qdrant = 独立容器（+1 服务要运维）%n");
        System.out.printf("事务一致性: pgvector = 与业务数据同库同事务；Qdrant = 跨系统，删文档需补偿%n");

        System.out.println("\n---------- 结论 ----------");
        System.out.printf("召回质量差异: Recall %+.2f%%，MRR %+.4f%n",
                (qdAgg.getRecall() - pgAgg.getRecall()) * 100, qdAgg.getMrr() - pgAgg.getMrr());
        System.out.printf("延迟差异: %+dms%n", qdAvg - pgAvg);

        // ========== ⑥ 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, finalK, 0.7, 0.3, 0.35, "n/a");
        recorder.record("W8-E7-vector-store", "vector_store", "pgvector", cfg, pgAgg, null, pgAvg,
                "pgvector HNSW，构建 " + pgBuildMs + "ms");
        recorder.record("W8-E7-vector-store", "vector_store", "qdrant", cfg, qdAgg, null, qdAvg,
                "Qdrant HNSW，构建 " + qdBuildMs + "ms");

        // ========== 断言 ==========
        assertEquals(cases.size(), pgMetrics.size());
        assertTrue(pgAgg.getApplicableCases() > 0 && qdAgg.getApplicableCases() > 0);
        // 两者召回率不应有数量级差异（都是 HNSW）
        assertTrue(Math.abs(qdAgg.getRecall() - pgAgg.getRecall()) < 0.15,
                String.format("两个 HNSW 实现的召回不应差异过大（pg=%.2f, qd=%.2f）",
                        pgAgg.getRecall(), qdAgg.getRecall()));
    }

    // ============================================================ Qdrant 操作

    private boolean isQdrantUp() {
        try (Response r = http.newCall(new Request.Builder()
                .url(QDRANT_URL + "/healthz").get().build()).execute()) {
            return r.isSuccessful();
        } catch (Exception e) {
            return false;
        }
    }

    /** 删除并重建 collection，写入全部向量 */
    private void rebuildQdrant(List<String> texts, List<float[]> vectors, long baseId) throws IOException {
        // 删除旧 collection
        try (Response r = http.newCall(new Request.Builder()
                .url(QDRANT_URL + "/collections/" + COLLECTION).delete().build()).execute()) {
            // 404 也正常
        }
        // 创建 collection（余弦距离 + 1024 维）
        ObjectNode create = mapper.createObjectNode();
        ObjectNode vectorsCfg = create.putObject("vectors");
        vectorsCfg.put("size", 1024);
        vectorsCfg.put("distance", "Cosine");
        send("PUT", "/collections/" + COLLECTION, create.toString());

        // 批量写入 points
        ObjectNode batch = mapper.createObjectNode();
        ArrayNode points = batch.putArray("points");
        for (int i = 0; i < texts.size(); i++) {
            ObjectNode p = points.addObject();
            p.put("id", baseId + i + 1);
            ArrayNode vecArray = p.putArray("vector");
            for (float v : vectors.get(i)) {
                vecArray.add(v);
            }
            ObjectNode payload = p.putObject("payload");
            payload.put("content", texts.get(i));
            payload.put("chunkIndex", i);
        }
        send("PUT", "/collections/" + COLLECTION + "/points?wait=true", batch.toString());
    }

    /** Qdrant 向量检索，返回 topK 内容 */
    private List<String> searchQdrant(float[] vec, int topK, int returnK) throws IOException {
        ObjectNode req = mapper.createObjectNode();
        ArrayNode vecArray = req.putArray("vector");
        for (float v : vec) {
            vecArray.add(v);
        }
        req.put("limit", topK);
        req.put("with_payload", true);

        ObjectNode resp = send("POST", "/collections/" + COLLECTION + "/points/search", req.toString());
        List<String> contents = new ArrayList<>();
        JsonNode result = resp.get("result");
        if (result != null && result.isArray()) {
            for (JsonNode item : result) {
                if (contents.size() >= returnK) {
                    break;
                }
                contents.add(item.path("payload").path("content").asText(""));
            }
        }
        return contents;
    }

    private ObjectNode send(String method, String path, String body) throws IOException {
        Request.Builder b = new Request.Builder().url(QDRANT_URL + path);
        if ("GET".equals(method)) {
            b.get();
        } else if ("DELETE".equals(method)) {
            b.delete();
        } else if ("PUT".equals(method)) {
            b.put(RequestBody.create(body, JSON));
        } else {
            b.post(RequestBody.create(body, JSON));
        }
        try (Response r = http.newCall(b.build()).execute()) {
            String s = r.body() == null ? "{}" : r.body().string();
            if (!r.isSuccessful()) {
                throw new IOException("Qdrant " + method + " " + path + " 失败 http=" + r.code() + " body=" + s);
            }
            return (ObjectNode) mapper.readTree(s);
        }
    }

    /** Docker stats 获取容器内存 */
    private String getContainerMemory() {
        try {
            Process p = new ProcessBuilder("docker", "stats", "bc-qdrant", "--no-stream",
                    "--format", "{{.MemUsage}}").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor(10, TimeUnit.SECONDS);
            return "Qdrant: " + out + "（pgvector 复用 PG，额外 0MB）";
        } catch (Exception e) {
            return "获取失败: " + e.getMessage();
        }
    }

    private float[] getQueryVector(String q) {
        return queryVecCache.computeIfAbsent(q, x -> embeddingService.embed(x));
    }
}
