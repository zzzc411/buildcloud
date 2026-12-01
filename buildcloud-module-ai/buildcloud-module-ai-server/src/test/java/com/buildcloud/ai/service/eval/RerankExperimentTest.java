package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.rerank.QwenRerankService;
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
 * 【E6】rerank 实验（W8，plan-sp-rag-optimization）
 *
 * <h3>要回答的问题</h3>
 * <p>当前 Precision@4 只有 <b>27.86%</b>——送到 LLM 的 4 个块里平均只有 1.1 个相关。
 * rerank 能不能显著提升这个数字？<b>代价（延迟）是多少？</b></p>
 *
 * <h3>实验设计</h3>
 * <table>
 *   <tr><th>组</th><th>流程</th><th>衡量</th></tr>
 *   <tr><td>A 基线</td><td>embedding top15 → 直接取 top4</td><td>Precision@4 / 延迟</td></tr>
 *   <tr><td><b>B rerank</b></td><td>embedding top15 → <b>rerank → top4</b></td>
 *       <td>同上（看提升与代价）</td></tr>
 * </table>
 *
 * <h3>关键：rerank 的延迟必须单独量化</h3>
 * <p>rerank 是**同步网络调用**，会直接加到用户等待时间上。
 * 所以要分别记录：召回延迟、rerank 延迟，以及端到端增量。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class RerankExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private QwenRerankService rerankService;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_988_001L;

    private final Map<String, float[]> queryVecCache = new LinkedHashMap<>();

    @BeforeEach
    public void setUp() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行；会调 rerank API）");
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
        // rerank 配置
        props.getRerank().setEnabled(true);
        props.getRerank().setModel("qwen3-rerank");
        props.getRerank().setBaseUrl("https://dashscope.aliyuncs.com/compatible-api/v1");
        props.getRerank().setApiKey(apiKey);
        props.getRerank().setTimeoutSeconds(30);
        props.getRerank().setInstruct(QwenRerankService.INSTRUCT_QA);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        rerankService = new QwenRerankService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);

        prepareKnowledgeBase();
    }

    @Test
    @DisplayName("【E6】rerank 效果对比：Precision 提升 vs 延迟代价")
    public void testRerankComparison() {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();

        int recallTopK = 15;
        int finalK = props.getRetrieval().getFinalTopK();

        List<RetrievalMetrics.CaseMetrics> baselineMetrics = new ArrayList<>();
        List<RetrievalMetrics.CaseMetrics> rerankMetrics = new ArrayList<>();
        long baselineLatencySum = 0;
        long rerankLatencySum = 0;
        int baselineRank1 = 0;
        int rerankRank1 = 0;

        for (EvalModels.EvalCase c : cases) {
            // ---------- A 基线：召回 top15 → 取前 4 ----------
            long t0 = System.currentTimeMillis();
            float[] vec = getQueryVector(c.getQuestion());
            List<VectorChunkRepository.SearchHit> recallHits =
                    chunkRepository.searchByVector(vec, recallTopK, TENANT, List.of(DOC_ID));
            baselineLatencySum += System.currentTimeMillis() - t0;

            List<String> baselineContents = recallHits.stream()
                    .limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList();
            var bm = RetrievalMetrics.computeCase(baselineContents, c.getExpectedKeywords(), finalK);
            baselineMetrics.add(bm);
            if (bm.getFirstHitRank() == 1) {
                baselineRank1++;
            }

            // ---------- B rerank：召回 top15 → rerank → 取前 4 ----------
            long t1 = System.currentTimeMillis();
            List<String> candidates = recallHits.stream()
                    .map(VectorChunkRepository.SearchHit::getContent).toList();
            List<QwenRerankService.RerankHit> reranked;
            try {
                reranked = rerankService.rerank(c.getQuestion(), candidates, finalK);
            } catch (Exception e) {
                // rerank 失败不应中断整轮（生产环境应有降级到基线）
                System.err.printf("[rerank 失败，降级到基线] %s: %s%n", c.getId(), e.getMessage());
                rerankMetrics.add(bm);
                rerankLatencySum += System.currentTimeMillis() - t1;
                continue;
            }
            rerankLatencySum += System.currentTimeMillis() - t1;

            List<String> rerankContents = reranked.stream()
                    .map(QwenRerankService.RerankHit::getContent).toList();
            var rm = RetrievalMetrics.computeCase(rerankContents, c.getExpectedKeywords(), finalK);
            rerankMetrics.add(rm);
            if (rm.getFirstHitRank() == 1) {
                rerankRank1++;
            }
        }

        var baseline = RetrievalMetrics.aggregate(baselineMetrics, finalK);
        var withRerank = RetrievalMetrics.aggregate(rerankMetrics, finalK);
        long baselineAvg = baselineLatencySum / Math.max(cases.size(), 1);
        long rerankAvg = rerankLatencySum / Math.max(cases.size(), 1);

        // ========== 输出 ==========
        System.out.println("\n========== E6 rerank 对比 ==========");
        System.out.printf("%-16s %10s %10s %10s %12s %12s%n",
                "方案", "Recall", "Hit@4", "MRR", "Precision@4", "Top1命中率");
        System.out.println("-".repeat(78));
        System.out.printf("%-16s %9.2f%% %9.2f%% %10.4f %11.2f%% %11.2f%%%n",
                "A 基线(无rerank)", baseline.getRecall() * 100, baseline.getHit() * 100,
                baseline.getMrr(), baseline.getPrecision() * 100,
                baselineRank1 * 100.0 / cases.size());
        System.out.printf("%-16s %9.2f%% %9.2f%% %10.4f %11.2f%% %11.2f%%%n",
                "B 加rerank", withRerank.getRecall() * 100, withRerank.getHit() * 100,
                withRerank.getMrr(), withRerank.getPrecision() * 100,
                rerankRank1 * 100.0 / cases.size());

        System.out.println("\n---------- 收益 vs 代价 ----------");
        System.out.printf("Precision@4: %+.2f%%  (%.2f%% → %.2f%%)%n",
                (withRerank.getPrecision() - baseline.getPrecision()) * 100,
                baseline.getPrecision() * 100, withRerank.getPrecision() * 100);
        System.out.printf("MRR        : %+.4f  (%.4f → %.4f)%n",
                withRerank.getMrr() - baseline.getMrr(), baseline.getMrr(), withRerank.getMrr());
        System.out.printf("Hit@4      : %+.2f%%%n", (withRerank.getHit() - baseline.getHit()) * 100);
        System.out.printf("Top1 命中率: %+.2f%%%n",
                (rerankRank1 - baselineRank1) * 100.0 / cases.size());
        System.out.printf("延迟       : 召回 %.0fms → 召回+rerank %.0fms（**+%dms**）%n",
                (double) baselineAvg, (double) rerankAvg, rerankAvg - baselineAvg);
        System.out.printf("单题 rerank 开销约 %.0fms（%d 个候选）%n", (double) rerankAvg, recallTopK);

        // ========== 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, finalK, 0.7, 0.3, 0.35,
                props.getRerank().getModel());
        recorder.record("W8-E6-rerank", "rerank", "off", cfg, baseline, null, baselineAvg,
                "无 rerank 基线");
        recorder.record("W8-E6-rerank", "rerank", "qwen3-rerank", cfg, withRerank, null, rerankAvg,
                "qwen3-rerank 精排 top15→top4");

        // ========== 断言 ==========
        assertEquals(cases.size(), baselineMetrics.size());
        assertTrue(baseline.getApplicableCases() > 0);
        // 不强制要求 rerank 提升（可能没提升），但要求它能跑通且有结果
        assertTrue(withRerank.getApplicableCases() > 0, "rerank 后应有结果");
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
        System.out.printf("%n[准备] 知识库 %d chunk（供 rerank 实验）%n", rows.size());
    }
}
