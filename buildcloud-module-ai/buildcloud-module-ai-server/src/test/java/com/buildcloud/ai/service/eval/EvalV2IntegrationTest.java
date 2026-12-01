package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.qa.QaAnswer;
import com.buildcloud.ai.service.qa.QaService;
import com.buildcloud.ai.service.retrieval.ContextAssembler;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 40 题评测 V2（W8，plan-sp-rag-optimization Phase 1 核心验收）
 *
 * <h3>这个测试的验收标准很特殊</h3>
 * <p><b>要求基线答对率 &lt; 100%</b>——如果还是 100%，说明题目太简单、知识库太小，
 * 整个优化专题就失去意义（测不出任何提升）。</p>
 *
 * <p>同时它产出<b>检索层指标</b>（Recall/Hit/MRR/Precision），
 * 这些指标零 LLM 成本，是后续 7 组实验的度量基础。</p>
 *
 * <h3>成本</h3>
 * <p>40 题 × 约 800 token = <b>约 32k token</b>。只有本测试需要真调 LLM，
 * 后续的分块/索引/召回实验全部用 {@link RetrievalMetrics} 零成本跑。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class EvalV2IntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private QaService qaService;
    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;
    private RetrievalMetricsHolder metricsHolder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_992_001L;

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过真实评测（设 BC_TEST_REAL_AI=true 才执行，约 32k token）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
        // 基线配置（W7 沿用）：chunk 300+60
        props.getChunk().setSize(300);
        props.getChunk().setOverlap(60);
        props.getChunk().setMinLength(30);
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
        props.getChat().setMaxTokens(300);
        props.getChat().setTemperature(0.1);
        props.getChat().setTimeoutSeconds(60);
        props.getRetrieval().setVectorTopK(15);
        props.getRetrieval().setKeywordTopK(15);
        props.getRetrieval().setFinalTopK(4);
        props.getRetrieval().setVectorWeight(0.7);
        props.getRetrieval().setKeywordWeight(0.3);
        props.getRetrieval().setRejectThreshold(0.35);
        props.getRetrieval().setNeighborExpand(false);

        ObjectMapper mapper = new ObjectMapper();
        QwenEmbeddingService embedding = new QwenEmbeddingService(props, mapper);
        QwenChatService chat = new QwenChatService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(), embedding, chunkRepository, props);
        qaService = new QaService(embedding,
                new HybridRetriever(chunkRepository, props),
                new ContextAssembler(props),
                chat, props);
        metricsHolder = new RetrievalMetricsHolder();

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("【P1 验收】40 题评测：基线答对率应 < 100%（有区分度）+ 产出检索指标")
    public void testEvalV2Baseline() {
        // ① 入库扩充后的知识库
        DocumentVectorizeService.VectorizeResult vec = vectorizeService.vectorize(
                DOC_ID, EvalKnowledgeBaseV2.DOC_NAME,
                EvalKnowledgeBaseV2.content().getBytes(StandardCharsets.UTF_8), TENANT);
        System.out.printf("%n========== P1 评测基建 ==========%n");
        System.out.printf("知识库: %d chunk, %d 字%n",
                vec.getChunkCount(), EvalKnowledgeBaseV2.content().length());

        // ② 跑 40 题
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build();
        assertEquals(40, cases.size(), "应有 40 题");

        int passed = 0;
        List<RetrievalMetrics.CaseMetrics> caseMetrics = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Map<String, int[]> levelStats = new java.util.LinkedHashMap<>();
        int totalTokens = 0;

        for (EvalModels.EvalCase c : cases) {
            QaAnswer ans = qaService.answer(c.getQuestion(), TENANT, List.of(DOC_ID));
            totalTokens += ans.totalTokens();

            // --- 判分（与 W7 同口径）---
            boolean ok;
            String content = ans.getContent() == null ? "" : ans.getContent();
            if (c.isExpectRejected()) {
                ok = Boolean.TRUE.equals(ans.getRejected()) || EvalRunner.looksLikeRefusal(content);
            } else if (Boolean.TRUE.equals(ans.getRejected())) {
                ok = false;
            } else {
                ok = c.getExpectedKeywords().stream().allMatch(content::contains);
            }
            if (ok) {
                passed++;
            } else {
                failures.add(c.getId() + "(" + c.getSourceNote() + "): " + abbreviate(content, 60));
            }

            // --- 分层统计 ---
            levelStats.computeIfAbsent(c.getSourceNote(), k -> new int[2]);
            levelStats.get(c.getSourceNote())[0] += ok ? 1 : 0;
            levelStats.get(c.getSourceNote())[1] += 1;

            // --- 检索指标（用检索到的 chunk 内容算）---
            List<String> rankedContents = ans.getRetrieval() == null || ans.getRetrieval().getHits() == null
                    ? List.of()
                    : ans.getRetrieval().getHits().stream()
                    .map(HybridRetriever.FusedHit::getContent).toList();
            caseMetrics.add(RetrievalMetrics.computeCase(
                    rankedContents, c.getExpectedKeywords(), props.getRetrieval().getFinalTopK()));
        }

        RetrievalMetrics.Aggregate agg = RetrievalMetrics.aggregate(
                caseMetrics, props.getRetrieval().getFinalTopK());
        metricsHolder.aggregate = agg;

        // ③ 输出报告
        double accuracy = (double) passed / cases.size();
        System.out.printf("%n========== 评测结果 ==========%n");
        System.out.printf("答对率: %d/%d = %.1f%%%n", passed, cases.size(), accuracy * 100);
        System.out.printf("检索指标: %s%n", agg.summary());
        System.out.printf("总 token: %d%n", totalTokens);

        System.out.println("\n---------- 分层统计 ----------");
        levelStats.forEach((level, stat) ->
                System.out.printf("%-16s %d/%d = %.0f%%%n",
                        level, stat[0], stat[1], stat[1] == 0 ? 0 : stat[0] * 100.0 / stat[1]));

        if (!failures.isEmpty()) {
            System.out.println("\n---------- 失败用例（调参依据）----------");
            failures.forEach(f -> System.out.println("  " + f));
        }

        // ④ 记录到数据库
        ExperimentRecorder recorder = new ExperimentRecorder(vectorDataSourceFactory, new ObjectMapper());
        recorder.record("W8-P1-baseline", "baseline", "S0-chunk300",
                ExperimentRecorder.configSnapshot(
                        props.getEmbedding().getModel(), 1024, 300, 60,
                        15, 15, 4, 0.7, 0.3, 0.35, props.getChat().getModel()),
                agg, accuracy, null,
                "P1 基线：扩充知识库(" + vec.getChunkCount() + " chunk) + 40 题");

        // ⑤ 验收
        assertTrue(agg.getApplicableCases() > 0, "应有可统计的检索用例");
        // **核心断言**：基线不能是 100%（否则没有区分度）
        assertTrue(accuracy < 1.0,
                String.format("基线答对率 %.0f%% 仍是满分——说明题目太简单或知识库太小，"
                        + "必须继续加难度（见 plan-sp-rag-optimization Phase 1 验收标准）", accuracy * 100));
        // 也要求不能太低（否则说明知识库或管道有问题）
        assertTrue(accuracy >= 0.30,
                String.format("基线答对率仅 %.0f%%，过低——需要检查知识库入库是否完整、检索是否正常", accuracy * 100));
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String flat = s.replaceAll("\\s+", " ");
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }

    /** 供后续实验复用的指标持有者（简单容器） */
    static class RetrievalMetricsHolder {
        RetrievalMetrics.Aggregate aggregate;
    }
}
