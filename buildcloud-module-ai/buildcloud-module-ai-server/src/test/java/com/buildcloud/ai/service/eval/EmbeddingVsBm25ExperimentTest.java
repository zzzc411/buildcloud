package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.retrieval.RrfFusion;
import com.buildcloud.ai.service.retrieval.bm25.Bm25Models;
import com.buildcloud.ai.service.retrieval.bm25.Bm25SearchService;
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
 * <b>核心对比实验：qwen embedding vs BM25（真分词）</b>
 *
 * <h3>要回答的问题</h3>
 * <p>W8 的 E4/E5 实验得出「混合检索不如纯向量」的结论，但那个实验用的关键词通道是
 * <b>pg_trgm</b>（字符三元组，不是真 BM25）。所以那个结论可能站不住——</p>
 * <p><b>本实验用真正的 BM25 + 中文分词重新验证</b>：</p>
 * <ol>
 *   <li>纯向量（qwen embedding，768/1024 维语义匹配）</li>
 *   <li><b>纯 BM25</b>（Lucene + SmartChineseAnalyzer 词级匹配）</li>
 *   <li>混合：向量 + BM25 加权</li>
 *   <li>混合：向量 + BM25 RRF</li>
 * </ol>
 *
 * <h3>要验证的假设</h3>
 * <table>
 *   <tr><th>#</th><th>假设</th><th>如何验证</th></tr>
 *   <tr><td>H1</td><td>BM25 在<b>专有名词/编号</b>上强于向量</td>
 *       <td>看 L4 层的 Recall 对比</td></tr>
 *   <tr><td>H2</td><td>向量在<b>口语化/语义</b>上强于 BM25</td>
 *       <td>看 L3 层的 Recall 对比</td></tr>
 *   <tr><td>H3</td><td><b>混合 > 各自单独</b>（真 BM25 下）</td>
 *       <td>看整体 Recall/Hit/MRR</td></tr>
 * </table>
 *
 * <h3>成本</h3>
 * <p>零 LLM 成本（只调 embedding + 本地 BM25）。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class EmbeddingVsBm25ExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private Bm25SearchService bm25Service;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_989_001L;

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
        bm25Service = new Bm25SearchService();
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);

        prepareKnowledgeBase();
    }

    @Test
    @DisplayName("【核心】embedding vs BM25 vs 混合：分层与整体对比")
    public void testEmbeddingVsBm25() throws Exception {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();

        int topK = 15;
        int finalK = props.getRetrieval().getFinalTopK();

        // ========== 三种检索方式，逐题收集排名 ==========
        Map<String, List<List<String>>> rankedByMode = new LinkedHashMap<>();
        rankedByMode.put("纯向量(qwen)", new ArrayList<>());
        rankedByMode.put("纯BM25(分词)", new ArrayList<>());
        rankedByMode.put("混合-加权(0.7:0.3)", new ArrayList<>());
        rankedByMode.put("混合-RRF", new ArrayList<>());

        // 用于分层的题目索引
        Map<String, List<Integer>> levelIndex = new LinkedHashMap<>();

        for (int i = 0; i < cases.size(); i++) {
            EvalModels.EvalCase c = cases.get(i);
            float[] vec = getQueryVector(c.getQuestion());

            // --- 向量检索 ---
            List<VectorChunkRepository.SearchHit> vectorHits =
                    chunkRepository.searchByVector(vec, topK, TENANT, List.of(DOC_ID));
            // --- BM25 检索 ---
            List<Bm25Models.Bm25Hit> bm25Hits = bm25Service.search(TENANT, DOC_ID, c.getQuestion(), topK);

            // 纯向量
            rankedByMode.get("纯向量(qwen)").add(contents(vectorHits));
            // 纯 BM25
            rankedByMode.get("纯BM25(分词)").add(bm25Hits.stream().map(Bm25Models.Bm25Hit::getContent).toList());

            // 混合-加权：把 BM25 分数归一化到 0~1 后加权（BM25 分数无上界，必须归一）
            double maxBm25 = bm25Hits.stream().mapToDouble(Bm25Models.Bm25Hit::getScore).max().orElse(1.0);
            Map<Long, Double> fusedWeighted = new LinkedHashMap<>();
            Map<Long, String> contentMap = new LinkedHashMap<>();
            for (var h : vectorHits) {
                fusedWeighted.merge(h.getChunkId(), 0.7 * h.getSimilarity(), (a, b) -> a + b);
                contentMap.put(h.getChunkId(), h.getContent());
            }
            for (var h : bm25Hits) {
                double norm = maxBm25 > 0 ? h.getScore() / maxBm25 : 0;
                fusedWeighted.merge(h.getChunkId(), 0.3 * norm, (a, b) -> a + b);
                contentMap.putIfAbsent(h.getChunkId(), h.getContent());
            }
            rankedByMode.get("混合-加权(0.7:0.3)").add(
                    fusedWeighted.entrySet().stream()
                            .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                            .map(e -> contentMap.get(e.getKey())).toList());

            // 混合-RRF
            List<VectorChunkRepository.SearchHit> bm25AsSearchHits = bm25Hits.stream().map(bh -> {
                var sh = new VectorChunkRepository.SearchHit();
                sh.setChunkId(bh.getChunkId());
                sh.setDocId(bh.getDocId());
                sh.setChunkIndex(bh.getChunkIndex());
                sh.setContent(bh.getContent());
                sh.setSimilarity(maxBm25 > 0 ? bh.getScore() / maxBm25 : 0d);
                return sh;
            }).toList();
            RrfFusion rrf = new RrfFusion(60, 1.0, 1.0);
            rankedByMode.get("混合-RRF").add(
                    rrf.fuse(vectorHits, bm25AsSearchHits, topK).stream()
                            .map(RrfFusion.FusedHit::getContent).toList());

            levelIndex.computeIfAbsent(c.getSourceNote(), k -> new ArrayList<>()).add(i);
        }

        // ========== 计算整体指标 ==========
        Map<String, RetrievalMetrics.Aggregate> overall = new LinkedHashMap<>();
        rankedByMode.forEach((mode, rankedList) -> {
            List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();
            for (int i = 0; i < cases.size(); i++) {
                metrics.add(RetrievalMetrics.computeCase(rankedList.get(i),
                        cases.get(i).getExpectedKeywords(), finalK));
            }
            overall.put(mode, RetrievalMetrics.aggregate(metrics, finalK));
        });

        // ========== 输出整体对比 ==========
        System.out.println("\n========== embedding vs BM25 整体对比 ==========");
        System.out.printf("%-22s %10s %10s %10s %12s%n",
                "检索方式", "Recall", "Hit@4", "MRR", "Precision@4");
        System.out.println("-".repeat(70));
        overall.forEach((mode, m) -> System.out.printf("%-22s %9.2f%% %9.2f%% %10.4f %11.2f%%%n",
                mode, m.getRecall() * 100, m.getHit() * 100, m.getMrr(), m.getPrecision() * 100));

        // ========== 分层对比（验证 H1/H2） ==========
        System.out.println("\n========== 分层对比（验证假设）==========");
        System.out.printf("%-16s %-20s %10s %10s%n", "难度层", "检索方式", "Recall", "MRR");
        System.out.println("-".repeat(60));
        Map<String, Map<String, RetrievalMetrics.Aggregate>> byLevel = new LinkedHashMap<>();
        for (String level : List.of("L3-colloquial", "L4-propernoun")) {
            List<Integer> idxs = levelIndex.get(level);
            if (idxs == null || idxs.isEmpty()) {
                continue;
            }
            Map<String, RetrievalMetrics.Aggregate> levelResult = new LinkedHashMap<>();
            for (String mode : List.of("纯向量(qwen)", "纯BM25(分词)")) {
                List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();
                for (int i : idxs) {
                    metrics.add(RetrievalMetrics.computeCase(
                            rankedByMode.get(mode).get(i), cases.get(i).getExpectedKeywords(), finalK));
                }
                var agg = RetrievalMetrics.aggregate(metrics, finalK);
                levelResult.put(mode, agg);
                System.out.printf("%-16s %-20s %9.2f%% %10.4f%n",
                        level, mode, agg.getRecall() * 100, agg.getMrr());
            }
            byLevel.put(level, levelResult);
        }

        // ========== 验证假设 ==========
        var vectorAgg = overall.get("纯向量(qwen)");
        var bm25Agg = overall.get("纯BM25(分词)");
        var hybridAgg = overall.get("混合-加权(0.7:0.3)");

        System.out.println("\n---------- 假设验证 ----------");
        System.out.printf("H1 BM25 在专有名词上强于向量？ ");
        var l4 = byLevel.get("L4-propernoun");
        if (l4 != null) {
            boolean h1 = l4.get("纯BM25(分词)").getRecall() > l4.get("纯向量(qwen)").getRecall();
            System.out.printf("%s（BM25 %.2f%% vs 向量 %.2f%%）%n", h1 ? "✅ 成立" : "❌ 不成立",
                    l4.get("纯BM25(分词)").getRecall() * 100, l4.get("纯向量(qwen)").getRecall() * 100);
        }
        System.out.printf("H2 向量在口语化上强于 BM25？ ");
        var l3 = byLevel.get("L3-colloquial");
        if (l3 != null) {
            boolean h2 = l3.get("纯向量(qwen)").getRecall() > l3.get("纯BM25(分词)").getRecall();
            System.out.printf("%s（向量 %.2f%% vs BM25 %.2f%%）%n", h2 ? "✅ 成立" : "❌ 不成立",
                    l3.get("纯向量(qwen)").getRecall() * 100, l3.get("纯BM25(分词)").getRecall() * 100);
        }
        boolean h3 = hybridAgg.getRecall() > Math.max(vectorAgg.getRecall(), bm25Agg.getRecall());
        System.out.printf("H3 混合优于各自单独？ %s（混合 %.2f%% vs 向量 %.2f%% / BM25 %.2f%%）%n",
                h3 ? "✅ 成立" : "❌ 不成立",
                hybridAgg.getRecall() * 100, vectorAgg.getRecall() * 100, bm25Agg.getRecall() * 100);

        // ========== 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, finalK, 0.7, 0.3, 0.35, "n/a");
        overall.forEach((mode, m) -> recorder.record("W8-E4b-embedding-vs-bm25", "retrieval_mode", mode,
                cfg, m, null, null, "embedding vs BM25 对比（真 Lucene BM25 + 中文分词）"));

        // ========== 断言 ==========
        assertEquals(4, overall.size());
        assertTrue(vectorAgg.getRecall() > 0.5, "向量召回应正常");
        assertTrue(bm25Agg.getRecall() > 0.3, "BM25 召回不应过低（说明分词或索引有问题）");
    }

    private List<String> contents(List<VectorChunkRepository.SearchHit> hits) {
        return hits.stream().map(VectorChunkRepository.SearchHit::getContent).toList();
    }

    private float[] getQueryVector(String q) {
        return queryVecCache.computeIfAbsent(q, x -> embeddingService.embed(x));
    }

    /**
     * 准备知识库：向量入库 + BM25 建索引（用同一份 chunk）
     */
    private void prepareKnowledgeBase() throws Exception {
        chunkRepository.deleteByDocId(DOC_ID, TENANT);
        StructuredChunker chunker = new StructuredChunker(100, 1200, 30, true);
        StructuredChunker.SplitResult split = chunker.split(EvalKnowledgeBaseV2.content());

        List<String> childTexts = split.getChildren().stream()
                .map(StructuredChunker.Chunk::getContent).toList();

        // --- 向量库 ---
        List<VectorChunkRepository.ChunkRow> rows = new ArrayList<>();
        List<Bm25Models.Bm25Doc> bm25Docs = new ArrayList<>();
        long idSeq = System.currentTimeMillis();
        int idx = 0;
        for (int i = 0; i < childTexts.size(); i += 10) {
            List<String> batch = childTexts.subList(i, Math.min(i + 10, childTexts.size()));
            List<float[]> vecs = embeddingService.embedBatch(batch);
            for (int j = 0; j < batch.size(); j++) {
                String text = batch.get(j);
                long id = ++idSeq;
                rows.add(VectorChunkRepository.ChunkRow.builder()
                        .id(id).docId(DOC_ID).chunkIndex(idx)
                        .content(text).embedding(vecs.get(j))
                        .charCount(text.length())
                        .tokenEstimate((int) Math.ceil(text.length() * 1.2))
                        .metadata("{}").tenantId(TENANT).build());
                bm25Docs.add(Bm25Models.Bm25Doc.of(id, DOC_ID, idx, text, TENANT));
                idx++;
            }
        }
        chunkRepository.replaceChunks(DOC_ID, rows, TENANT);
        // --- BM25 索引 ---
        bm25Service.rebuildIndex(TENANT, DOC_ID, bm25Docs);

        System.out.printf("%n[准备] 知识库 %d chunk（向量 + BM25 双索引）%n", rows.size());
        // 顺便展示分词效果
        var tk = bm25Service.explainTokenize("材料进场核验 GB50300 检验批");
        System.out.printf("[分词示例] 「材料进场核验 GB50300 检验批」→ %s%n", tk.getTokens());
    }
}
