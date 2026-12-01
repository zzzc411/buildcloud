package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
import com.buildcloud.ai.service.retrieval.RrfFusion;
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
 * 召回层融合策略对比实验（W8，plan-sp-rag-optimization E4 + E5）
 *
 * <h3>三个问题</h3>
 * <ol>
 *   <li><b>E4</b>：向量与关键词的权重怎么配？（纯向量 1:0 / 基线 0.7:0.3 / 均衡 0.5:0.5）</li>
 *   <li><b>E5</b>：<b>RRF 与加权融合谁更好？</b>（本项目引入 RRF 的核心动机：
 *       trgm 分数太低，加权后关键词通道形同虚设）</li>
 *   <li>对照：纯关键词 0:1（验证关键词通道单独的能力）</li>
 * </ol>
 *
 * <h3>成本</h3>
 * <p><b>零 LLM 成本</b>——只用 Recall/Hit/MRR/Precision。每组都要重新 embed 40 个问题，
 * 这是唯一的开销（约 40 × 30 token × 5 组 = 6000 token）。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class FusionStrategyExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_990_001L;

    /** 缓存查询向量（5 组实验复用，省 embedding 调用） */
    private final Map<String, float[]> queryVectorCache = new LinkedHashMap<>();

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行；本实验只调 embedding）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
        props.getEmbedding().setProvider("qwen");
        props.getEmbedding().setModel("qwen3.7-text-embedding-flash");
        props.getEmbedding().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getEmbedding().setApiKey(apiKey);
        props.getEmbedding().setDimension(1024);
        props.getEmbedding().setBatchSize(10);
        props.getRetrieval().setVectorTopK(15);
        props.getRetrieval().setKeywordTopK(15);
        props.getRetrieval().setFinalTopK(4);
        props.getRetrieval().setRejectThreshold(0.35);
        props.getRetrieval().setNeighborExpand(false);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);

        // 统一用 S4 的最优分块（child=100 + 父子块），把"分块"这个变量固定住
        prepareKnowledgeBase();
    }

    @Test
    @DisplayName("【E4+E5】融合策略对比：纯向量 / 加权 / RRF / 纯关键词")
    public void testFusionComparison() {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();

        Map<String, RetrievalMetrics.Aggregate> results = new LinkedHashMap<>();

        // ---- 纯向量 1:0 ----
        results.put("纯向量(1.0:0)", runWeighted(cases, 1.0, 0.0));
        // ---- 基线 0.7:0.3 ----
        results.put("加权(0.7:0.3)", runWeighted(cases, 0.7, 0.3));
        // ---- 均衡 0.5:0.5 ----
        results.put("加权(0.5:0.5)", runWeighted(cases, 0.5, 0.5));
        // ---- 偏关键词 0.3:0.7 ----
        results.put("加权(0.3:0.7)", runWeighted(cases, 0.3, 0.7));
        // ---- 纯关键词 0:1 ----
        results.put("纯关键词(0:1.0)", runWeighted(cases, 0.0, 1.0));
        // ---- RRF ----
        results.put("RRF(k=60)", runRrf(cases, 60));

        // ========== 输出对比 ==========
        System.out.println("\n========== E4+E5 融合策略对比 ==========");
        System.out.printf("%-22s %10s %10s %10s %12s%n",
                "配置", "Recall", "Hit@4", "MRR", "Precision@4");
        System.out.println("-".repeat(70));
        results.forEach((name, m) -> System.out.printf("%-22s %9.2f%% %9.2f%% %10.4f %11.2f%%%n",
                name, m.getRecall() * 100, m.getHit() * 100, m.getMrr(), m.getPrecision() * 100));

        // 找出最优（按 Hit 优先，然后 Precision）
        String best = results.entrySet().stream()
                .max((a, b) -> {
                    int c = Double.compare(a.getValue().getHit(), b.getValue().getHit());
                    return c != 0 ? c : Double.compare(a.getValue().getPrecision(), b.getValue().getPrecision());
                }).map(Map.Entry::getKey).orElse("N/A");

        RetrievalMetrics.Aggregate weighted = results.get("加权(0.7:0.3)");
        RetrievalMetrics.Aggregate rrf = results.get("RRF(k=60)");
        RetrievalMetrics.Aggregate vectorOnly = results.get("纯向量(1.0:0)");
        RetrievalMetrics.Aggregate keywordOnly = results.get("纯关键词(0:1.0)");

        System.out.printf("%n最优: %s%n", best);
        System.out.println("\n---------- 关键对比 ----------");
        System.out.printf("RRF vs 加权(0.7:0.3):  Hit %+.2f%%  MRR %+.4f  Prec %+.2f%%%n",
                (rrf.getHit() - weighted.getHit()) * 100,
                rrf.getMrr() - weighted.getMrr(),
                (rrf.getPrecision() - weighted.getPrecision()) * 100);
        System.out.printf("关键词通道单独: Recall %.2f%%（对比纯向量 %.2f%%）%n",
                keywordOnly.getRecall() * 100, vectorOnly.getRecall() * 100);
        System.out.printf("混合(加权) vs 纯向量: Recall %+.2f%%%n",
                (weighted.getRecall() - vectorOnly.getRecall()) * 100);
        System.out.printf("混合(RRF) vs 纯向量:  Recall %+.2f%%%n",
                (rrf.getRecall() - vectorOnly.getRecall()) * 100);

        // ========== 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, 4, 0.7, 0.3, 0.35, "n/a");
        results.forEach((name, m) -> recorder.record("W8-E4E5-fusion", "fusion_strategy", name,
                cfg, m, null, null, "E4/E5 融合策略对比（零 LLM）"));

        // ========== 断言 ==========
        assertEquals(6, results.size(), "应跑完 6 组");
        // 至少能证明：混合检索不劣于纯向量
        assertTrue(weighted.getRecall() >= vectorOnly.getRecall() - 0.05,
                "混合检索的召回不应显著低于纯向量");
    }

    /**
     * 加权融合
     */
    private RetrievalMetrics.Aggregate runWeighted(List<EvalModels.EvalCase> cases,
                                                    double vw, double kw) {
        props.getRetrieval().setVectorWeight(vw);
        props.getRetrieval().setKeywordWeight(kw);
        HybridRetriever retriever = new HybridRetriever(chunkRepository, props);
        List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();

        for (EvalModels.EvalCase c : cases) {
            float[] vec = getQueryVector(c.getQuestion());
            // 权重为 0 时，该通道可能不返回结果；HybridRetriever 内部按权重相乘
            HybridRetriever.RetrievalResult rr = retriever.retrieve(vec, c.getQuestion(), TENANT,
                    List.of(DOC_ID));
            List<String> contents = rr.getHits() == null ? List.of()
                    : rr.getHits().stream().map(HybridRetriever.FusedHit::getContent).toList();
            metrics.add(RetrievalMetrics.computeCase(contents, c.getExpectedKeywords(),
                    props.getRetrieval().getFinalTopK()));
        }
        return RetrievalMetrics.aggregate(metrics, props.getRetrieval().getFinalTopK());
    }

    /**
     * RRF 融合：直接调 chunkRepository 的两路检索，再用 RrfFusion 合并
     */
    private RetrievalMetrics.Aggregate runRrf(List<EvalModels.EvalCase> cases, int k) {
        RrfFusion fusion = new RrfFusion(k, 1.0, 1.0);
        List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();

        for (EvalModels.EvalCase c : cases) {
            float[] vec = getQueryVector(c.getQuestion());
            // 两路原始检索
            List<VectorChunkRepository.SearchHit> vectorHits = chunkRepository.searchByVector(
                    vec, props.getRetrieval().getVectorTopK(), TENANT, List.of(DOC_ID));
            List<VectorChunkRepository.SearchHit> keywordHits = chunkRepository.searchByKeyword(
                    c.getQuestion(), props.getRetrieval().getKeywordTopK(), TENANT, List.of(DOC_ID));

            List<RrfFusion.FusedHit> fused = fusion.fuse(vectorHits, keywordHits,
                    props.getRetrieval().getFinalTopK());
            List<String> contents = fused.stream().map(RrfFusion.FusedHit::getContent).toList();
            metrics.add(RetrievalMetrics.computeCase(contents, c.getExpectedKeywords(),
                    props.getRetrieval().getFinalTopK()));
        }
        return RetrievalMetrics.aggregate(metrics, props.getRetrieval().getFinalTopK());
    }

    /** 缓存查询向量（40 题 × 6 组会重复 embed，缓存后可省 5/6 的 embedding 调用） */
    private float[] getQueryVector(String question) {
        return queryVectorCache.computeIfAbsent(question, q -> embeddingService.embed(q));
    }

    /**
     * 准备知识库：用 S4 的最优分块（child=100 + 父子块 + 路径注入）
     */
    private void prepareKnowledgeBase() {
        chunkRepository.deleteByDocId(DOC_ID, TENANT);
        StructuredChunker chunker = new StructuredChunker(100, 1200, 30, true);
        StructuredChunker.SplitResult split = chunker.split(EvalKnowledgeBaseV2.content());

        List<String> childTexts = split.getChildren().stream()
                .map(StructuredChunker.Chunk::getContent).toList();
        Map<Long, String> parentMap = new LinkedHashMap<>();
        split.getParents().forEach(p -> parentMap.put(p.getId(), p.getContent()));

        System.out.printf("%n[准备] 知识库 %d 子块 / %d 父块%n",
                split.getChildren().size(), split.getParents().size());

        // 向量化入库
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
    }
}
