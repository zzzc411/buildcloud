package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.retrieval.QueryRewriter;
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
 * 【E3】查询转写实验（W8，plan-sp-rag-optimization）
 *
 * <h3>要回答的问题</h3>
 * <p>用 LLM 把口语化问题改写成检索友好查询，能不能提升召回？
 * <b>代价（+1 次 LLM 调用、+几百 ms）值不值？</b></p>
 *
 * <h3>重点看 L3 口语化层</h3>
 * <p>这是转写最该发挥作用的层。如果 L3 没有提升，说明这两个 mock 场景下转写就是多余成本。</p>
 *
 * <h3>成本</h3>
 * <p>40 题 × (改写 ~150 token + embedding) ≈ <b>8000 token</b>（改写用 qwen-flash 免费额度）。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class QueryRewriteExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private QueryRewriter queryRewriter;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_985_001L;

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
        props.getChat().setProvider("qwen");
        props.getChat().setModel("qwen-flash");
        props.getChat().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getChat().setApiKey(apiKey);
        props.getChat().setMaxTokens(100);
        props.getChat().setTemperature(0.1);
        props.getChat().setTimeoutSeconds(30);
        props.getRetrieval().setFinalTopK(4);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        QwenChatService chat = new QwenChatService(props, mapper);
        queryRewriter = new QueryRewriter(chat, props);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);

        prepareKnowledgeBase();
    }

    @Test
    @DisplayName("【E3】查询转写效果：原问题 vs 改写后")
    public void testQueryRewrite() {
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())
                .toList();
        int topK = 15;
        int finalK = props.getRetrieval().getFinalTopK();

        List<RetrievalMetrics.CaseMetrics> baselineMetrics = new ArrayList<>();
        List<RetrievalMetrics.CaseMetrics> rewriteMetrics = new ArrayList<>();
        Map<String, List<RetrievalMetrics.CaseMetrics>> baselineByLevel = new LinkedHashMap<>();
        Map<String, List<RetrievalMetrics.CaseMetrics>> rewriteByLevel = new LinkedHashMap<>();
        int totalTokens = 0;
        long rewriteLatencySum = 0;
        int rewriteCount = 0;

        System.out.println("\n========== E3 查询转写示例 ==========");
        for (EvalModels.EvalCase c : cases) {
            // ---------- A 基线：原问题直接检索 ----------
            float[] origVec = embeddingService.embed(c.getQuestion());
            List<VectorChunkRepository.SearchHit> origHits =
                    chunkRepository.searchByVector(origVec, topK, TENANT, List.of(DOC_ID));
            var bm = RetrievalMetrics.computeCase(
                    origHits.stream().limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList(),
                    c.getExpectedKeywords(), finalK);
            baselineMetrics.add(bm);
            baselineByLevel.computeIfAbsent(c.getSourceNote(), k -> new ArrayList<>()).add(bm);

            // ---------- B 转写后检索 ----------
            QueryRewriter.RewriteResult rr = queryRewriter.rewrite(c.getQuestion());
            totalTokens += (rr.getPromptTokens() == null ? 0 : rr.getPromptTokens())
                    + (rr.getCompletionTokens() == null ? 0 : rr.getCompletionTokens());
            rewriteLatencySum += rr.getLatencyMs() == null ? 0 : rr.getLatencyMs();
            if (rr.isDidRewrite()) {
                rewriteCount++;
            }

            float[] newVec = embeddingService.embed(rr.getRewrittenText());
            List<VectorChunkRepository.SearchHit> newHits =
                    chunkRepository.searchByVector(newVec, topK, TENANT, List.of(DOC_ID));
            var rm = RetrievalMetrics.computeCase(
                    newHits.stream().limit(finalK).map(VectorChunkRepository.SearchHit::getContent).toList(),
                    c.getExpectedKeywords(), finalK);
            rewriteMetrics.add(rm);
            rewriteByLevel.computeIfAbsent(c.getSourceNote(), k -> new ArrayList<>()).add(rm);

            // 只打印 L3 口语化层的改写效果（最典型）
            if ("L3-colloquial".equals(c.getSourceNote())) {
                System.out.printf("[%s]%n  原问题: %s%n  改写后: %s%n  Hit: %s → %s%n",
                        c.getId(), c.getQuestion(), rr.getRewrittenText(),
                        bm.getHit() > 0 ? "✅" : "❌", rm.getHit() > 0 ? "✅" : "❌");
            }
        }

        var baseline = RetrievalMetrics.aggregate(baselineMetrics, finalK);
        var withRewrite = RetrievalMetrics.aggregate(rewriteMetrics, finalK);

        // ========== 输出整体 ==========
        System.out.println("\n========== E3 查询转写整体对比 ==========");
        System.out.printf("%-16s %10s %10s %10s %12s%n",
                "方案", "Recall", "Hit@4", "MRR", "Precision@4");
        System.out.println("-".repeat(66));
        System.out.printf("%-16s %9.2f%% %9.2f%% %10.4f %11.2f%%%n",
                "A 原问题", baseline.getRecall() * 100, baseline.getHit() * 100,
                baseline.getMrr(), baseline.getPrecision() * 100);
        System.out.printf("%-16s %9.2f%% %9.2f%% %10.4f %11.2f%%%n",
                "B 转写后", withRewrite.getRecall() * 100, withRewrite.getHit() * 100,
                withRewrite.getMrr(), withRewrite.getPrecision() * 100);
        System.out.printf("%n收益: Recall %+.2f%%  Hit %+.2f%%  MRR %+.4f%n",
                (withRewrite.getRecall() - baseline.getRecall()) * 100,
                (withRewrite.getHit() - baseline.getHit()) * 100,
                withRewrite.getMrr() - baseline.getMrr());
        System.out.printf("代价: +%.0fms/题（改写）, %d token 总消耗, %d/%d 题实际发生改写%n",
                (double) rewriteLatencySum / Math.max(cases.size(), 1), totalTokens,
                rewriteCount, cases.size());

        // ========== 分层对比 ==========
        System.out.println("\n========== 分层对比 ==========");
        System.out.printf("%-16s %10s %10s %10s%n", "难度层", "原Recall", "改Recall", "变化");
        System.out.println("-".repeat(50));
        for (String level : List.of("L1-direct", "L2-cross", "L3-colloquial", "L4-propernoun", "L5-coreference")) {
            var bl = baselineByLevel.get(level);
            var rl = rewriteByLevel.get(level);
            if (bl == null || rl == null) {
                continue;
            }
            var bAgg = RetrievalMetrics.aggregate(bl, finalK);
            var rAgg = RetrievalMetrics.aggregate(rl, finalK);
            System.out.printf("%-16s %9.2f%% %9.2f%% %+9.2f%%%n",
                    level, bAgg.getRecall() * 100, rAgg.getRecall() * 100,
                    (rAgg.getRecall() - bAgg.getRecall()) * 100);
        }

        // ========== 落库 ==========
        Map<String, Object> cfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 100, 0, 15, 15, finalK, 0.7, 0.3, 0.35,
                props.getChat().getModel());
        recorder.record("W8-E3-query-rewrite", "query_rewrite", "off", cfg, baseline, null, null,
                "原问题直接检索");
        recorder.record("W8-E3-query-rewrite", "query_rewrite", "llm-rewrite", cfg, withRewrite, null,
                rewriteLatencySum / Math.max(cases.size(), 1),
                "LLM 改写后检索，改写 " + rewriteCount + "/" + cases.size() + " 题");

        // ========== 断言 ==========
        assertEquals(cases.size(), baselineMetrics.size());
        assertTrue(baseline.getApplicableCases() > 0);
        assertTrue(totalTokens > 0, "应消耗 token（证明真的调了 LLM）");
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
    }
}
