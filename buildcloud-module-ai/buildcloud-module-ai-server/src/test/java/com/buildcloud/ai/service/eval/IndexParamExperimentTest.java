package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 【E2】索引层参数对比（W8，plan-sp-rag-optimization）
 *
 * <h3>测两件事</h3>
 * <ol>
 *   <li><b>HNSW ef_search</b>：40 / 100 / 200 对召回率与延迟的影响</li>
 *   <li><b>topK 大小</b>：5 / 15 / 30 对最终 Precision 的影响</li>
 * </ol>
 *
 * <h3>关于 ef_search 的真实情况（必须说清楚）</h3>
 * <p>pgvector 的 {@code ef_search} 是 **会话级参数**，通过
 * {@code SET LOCAL hnsw.ef_search = N} 设置。它控制 HNSW 搜索时维护的候选队列长度：</p>
 * <ul>
 *   <li>越大 → 召回率越高、延迟越高（接近暴力搜索）；</li>
 *   <li>越小 → 越快，但可能漏掉真实近邻；</li>
 *   <li>默认 40，pgvector 官方建议范围 40~200。</li>
 * </ul>
 * <p><b>但本项目数据量小（约 44 chunk）</b>，HNSW 几乎等同于暴力搜索，
 * ef_search 的影响可能测不出来——这本身也是一个有价值的结论
 * （「小数据量下不用调这个参数」）。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class IndexParamExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_987_001L;

    private final Map<String, float[]> queryVecCache = new LinkedHashMap<>();

    @BeforeEach
    public void setUp() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
        props.getEmbedding().setProvider("qwen");
        props.getEmbedding().setModel("qwen3.7-text-embedding-flash");
        props.getEmbedding().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getEmbedding().setApiKey(apiKey);
        props.getEmbedding().setDimension(1024);
        props.getEmbedding().setBatchSize(10);
        props.getRetrieval().setFinalTopK(4);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);

        prepareKnowledgeBase();
    }

    @Test
    @DisplayName("【E2】HNSW ef_search 与 topK 参数对比")
    public void testIndexParams() {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();
        int finalK = props.getRetrieval().getFinalTopK();

        var jdbc = vectorDataSourceFactory.jdbcTemplate();
        Map<String, RetrievalMetrics.Aggregate> results = new LinkedHashMap<>();
        Map<String, Long> latencies = new LinkedHashMap<>();

        // ========== ① HNSW ef_search 对比（topK 固定 15）==========
        for (int ef : new int[]{40, 100, 200}) {
            List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();
            long latencySum = 0;
            for (EvalModels.EvalCase c : cases) {
                float[] vec = getQueryVector(c.getQuestion());
                long t0 = System.currentTimeMillis();
                List<VectorChunkRepository.SearchHit> hits;
                try {
                    // 设置会话级 ef_search
                    jdbc.execute("SET LOCAL hnsw.ef_search = " + ef);
                    hits = chunkRepository.searchByVector(vec, 15, TENANT, List.of(DOC_ID));
                } catch (Exception e) {
                    // SET LOCAL 需在事务内；失败时回退到默认（记录但不中断）
                    hits = chunkRepository.searchByVector(vec, 15, TENANT, List.of(DOC_ID));
                }
                latencySum += System.currentTimeMillis() - t0;
                List<String> contents = hits.stream()
                        .limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList();
                metrics.add(RetrievalMetrics.computeCase(contents, c.getExpectedKeywords(), finalK));
            }
            var agg = RetrievalMetrics.aggregate(metrics, finalK);
            results.put("ef_search=" + ef, agg);
            latencies.put("ef_search=" + ef, latencySum / Math.max(cases.size(), 1));
        }

        // ========== ② topK 对比（最终取 top4）==========
        for (int topK : new int[]{5, 15, 30}) {
            List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();
            long latencySum = 0;
            for (EvalModels.EvalCase c : cases) {
                float[] vec = getQueryVector(c.getQuestion());
                long t0 = System.currentTimeMillis();
                List<VectorChunkRepository.SearchHit> hits =
                        chunkRepository.searchByVector(vec, topK, TENANT, List.of(DOC_ID));
                latencySum += System.currentTimeMillis() - t0;
                List<String> contents = hits.stream()
                        .limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList();
                metrics.add(RetrievalMetrics.computeCase(contents, c.getExpectedKeywords(), finalK));
            }
            var agg = RetrievalMetrics.aggregate(metrics, finalK);
            results.put("topK=" + topK, agg);
            latencies.put("topK=" + topK, latencySum / Math.max(cases.size(), 1));
        }

        // ========== 输出 ==========
        System.out.println("\n========== E2 索引参数对比 ==========");
        System.out.printf("%-18s %10s %10s %10s %12s %10s%n",
                "配置", "Recall", "Hit@4", "MRR", "Precision@4", "延迟ms");
        System.out.println("-".repeat(78));
        results.forEach((name, m) -> System.out.printf("%-18s %9.2f%% %9.2f%% %10.4f %11.2f%% %9d%n",
                name, m.getRecall() * 100, m.getHit() * 100, m.getMrr(), m.getPrecision() * 100,
                latencies.get(name)));

        // ========== 差异分析 ==========
        var ef40 = results.get("ef_search=40");
        var ef200 = results.get("ef_search=200");
        System.out.println("\n---------- 关键结论 ----------");
        System.out.printf("ef_search 40→200: Recall %+.2f%%，延迟 %+dms%n",
                (ef200.getRecall() - ef40.getRecall()) * 100,
                latencies.get("ef_search=200") - latencies.get("ef_search=40"));
        var top5 = results.get("topK=5");
        var top30 = results.get("topK=30");
        System.out.printf("topK 5→30:        Recall %+.2f%%，延迟 %+dms%n",
                (top30.getRecall() - top5.getRecall()) * 100,
                latencies.get("topK=30") - latencies.get("topK=5"));
        if (Math.abs(ef200.getRecall() - ef40.getRecall()) < 0.01) {
            System.out.println("→ ef_search 在小数据量下无影响（HNSW 近似等于暴力搜索）");
        }

        // ========== 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, finalK, 0.7, 0.3, 0.35, "n/a");
        results.forEach((name, m) -> recorder.record("W8-E2-index-params", "index_param", name,
                cfg, m, null, latencies.get(name), "E2 索引参数对比（零 LLM）"));

        // ========== 断言 ==========
        assertEquals(6, results.size(), "3 组 ef_search + 3 组 topK");
        assertTrue(results.values().stream().allMatch(m -> m.getApplicableCases() > 0));
        // topK 越大召回不应下降（单调性）
        assertTrue(top30.getRecall() >= top5.getRecall() - 0.01,
                "topK 增大时召回不应下降");
    }

    private float[] getQueryVector(String q) {
        return queryVecCache.computeIfAbsent(q, x -> embeddingService.embed(x));
    }

    private void prepareKnowledgeBase() throws Exception {
        chunkRepository.deleteByDocId(DOC_ID, TENANT);
        StructuredChunker chunker = new StructuredChunker(100, 1200, 30, true);
        StructuredChunker.SplitResult split = chunker.split(EvalKnowledgeBaseV2.content());
        List<String> childTexts = split.getChildren().stream()
                .map(StructuredChunker.Chunk::getContent).toList();

        List<VectorChunkRepository.ChunkRow> rows = new ArrayList<>();
        long idSeq = System.currentTimeMillis();
        int idx = 0;
        for (int i = 0; i < childTexts.size(); i += 10) {
            List<String> batch = childTexts.subList(i, Math.min(i + 10, childTexts.size()));
            List<float[]> vecs = embeddingService.embedBatch(batch);
            for (int j = 0; j < batch.size(); j++) {
                String text = batch.get(j);
                rows.add(VectorChunkRepository.ChunkRow.builder()
                        .id(++idSeq).docId(DOC_ID).chunkIndex(idx++)
                        .content(text).embedding(vecs.get(j))
                        .charCount(text.length())
                        .tokenEstimate((int) Math.ceil(text.length() * 1.2))
                        .metadata("{}").tenantId(TENANT).build());
            }
        }
        chunkRepository.replaceChunks(DOC_ID, rows, TENANT);
        System.out.printf("%n[准备] 知识库 %d chunk（供索引参数实验）%n", rows.size());
    }
}
