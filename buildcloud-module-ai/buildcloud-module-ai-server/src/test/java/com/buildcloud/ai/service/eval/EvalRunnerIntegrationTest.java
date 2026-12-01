package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 20 条评测集真实运行（W7-P5 核心验收，spec §9 W7「答对率 ≥ 80%」）
 *
 * <h3>成本</h3>
 * <p>20 题 × (向量化 ~40 token + 问答 ~300 token) ≈ <b>7000 token</b>。
 * embedding 约 ¥0.0009，chat 在免费额度内。默认跳过，需 {@code BC_TEST_REAL_AI=true}。</p>
 *
 * <h3>这个测试会输出完整评测报告</h3>
 * <p>包括每题的对错、失败原因、关键词命中情况、token 消耗——直接用于
 * {@code docs/testing/eval-qa-set.md} 的撰写。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class EvalRunnerIntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private EvalRunner evalRunner;
    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_995_001L;

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过真实评测（设 BC_TEST_REAL_AI=true 才执行，约 7000 token）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
        // 分块参数：这是 Phase 5 要对比的核心变量之一，先给一组基线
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
        // 评测时把 max_tokens 压低：答案应该简明，长回答只是烧 token
        props.getChat().setMaxTokens(300);
        props.getChat().setTemperature(0.1);   // 评测要稳定，温度调低
        props.getChat().setTimeoutSeconds(60);
        props.getRetrieval().setVectorTopK(15);
        props.getRetrieval().setKeywordTopK(15);
        props.getRetrieval().setFinalTopK(4);
        props.getRetrieval().setVectorWeight(0.7);
        props.getRetrieval().setKeywordWeight(0.3);
        // 真实 embedding 的相似度分布较高（实测相关题 0.62），阈值取 0.35
        props.getRetrieval().setRejectThreshold(0.35);
        props.getRetrieval().setNeighborExpand(false);

        ObjectMapper mapper = new ObjectMapper();
        QwenEmbeddingService embedding = new QwenEmbeddingService(props, mapper);
        QwenChatService chat = new QwenChatService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(), embedding, chunkRepository, props);
        QaService qaService = new QaService(embedding,
                new HybridRetriever(chunkRepository, props),
                new ContextAssembler(props),
                chat, props);
        evalRunner = new EvalRunner(qaService, props);

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("20 条评测集：答对率应 ≥ 80%")
    public void testEval20() {
        // ① 上传知识库
        DocumentVectorizeService.VectorizeResult vec = vectorizeService.vectorize(
                DOC_ID, EvalKnowledgeBase.DOC_NAME,
                EvalKnowledgeBase.content().getBytes(StandardCharsets.UTF_8), TENANT);
        System.out.printf("%n[评测] 知识库入库：%d 个 chunk，%d 字，model=%s%n",
                vec.getChunkCount(), vec.getCharCount(), vec.getEmbeddingModel());

        // ② 跑 20 题
        List<EvalModels.EvalCase> cases = EvalCaseSet.build();
        EvalModels.EvalReport report = evalRunner.run("BASELINE-001", cases,
                List.of(DOC_ID), TENANT);

        // ③ 输出详细报告（直接用于 docs/testing/eval-qa-set.md）
        System.out.println("\n========== 评测明细 ==========");
        System.out.printf("%-5s %-6s %-8s %-40s %s%n", "ID", "结果", "拒答", "问题", "失败原因/命中");
        for (EvalModels.EvalResult r : report.getResults()) {
            System.out.printf("%-5s %-6s %-8s %-40s %s%n",
                    r.getCaseId(), r.isPassed() ? "✅" : "❌", r.isRejected() ? "是" : "否",
                    abbreviate(r.getQuestion(), 38),
                    r.isPassed()
                            ? ("命中 " + r.getHitKeywords())
                            : abbreviate(r.getFailReason(), 60));
        }

        System.out.println("\n========== 汇总 ==========");
        System.out.printf("答对率: %d/%d = %.1f%%%n",
                report.getPassedCases(), report.getTotalCases(), report.getAccuracy() * 100);
        System.out.printf("总 token: %d（prompt %d + completion %d）%n",
                report.totalTokens(), report.getTotalPromptTokens(), report.getTotalCompletionTokens());
        System.out.printf("平均耗时: %d ms/题，总耗时: %d ms%n",
                report.getAvgLatencyMs(), report.getTotalLatencyMs());
        System.out.printf("配置快照: %s%n", report.getConfig().summary());

        // ④ 验收断言：spec §9 W7 要求 ≥ 80%
        assertTrue(report.getAccuracy() >= 0.80,
                String.format("答对率 %.1f%% 未达 80%% 目标（%d/%d），"
                                + "失败用例详见上方明细；调参方向见 docs/testing/eval-qa-set.md",
                        report.getAccuracy() * 100, report.getPassedCases(), report.getTotalCases()));
    }

    /**
     * 专项验证：拒答用例必须全部拒对（防幻觉的底线）
     *
     * <p>为什么单独一个测试：拒答失败是**最严重的**失败类型（编造规范条文），
     * 它的权重应该高于普通答错。这里要求 5 条拒答题全部通过。</p>
     */
    @Test
    @DisplayName("拒答专项：5 条无关问题必须全部正确拒答（防幻觉底线）")
    public void testRejectCasesMustAllPass() {
        vectorizeService.vectorize(DOC_ID, EvalKnowledgeBase.DOC_NAME,
                EvalKnowledgeBase.content().getBytes(StandardCharsets.UTF_8), TENANT);

        List<EvalModels.EvalCase> rejectCases = EvalCaseSet.build().stream()
                .filter(EvalModels.EvalCase::isExpectRejected)
                .toList();
        assertEquals(5, rejectCases.size(), "应有 5 条拒答用例");

        EvalModels.EvalReport report = evalRunner.run("REJECT-ONLY-001", rejectCases,
                List.of(DOC_ID), TENANT);

        System.out.println("\n========== 拒答专项 ==========");
        for (EvalModels.EvalResult r : report.getResults()) {
            System.out.printf("%s %s → %s%n", r.getCaseId(),
                    r.isPassed() ? "✅" : "❌", abbreviate(r.getAnswer(), 70));
        }
        System.out.printf("拒答正确率: %d/%d%n", report.getPassedCases(), report.getTotalCases());

        assertEquals(rejectCases.size(), report.getPassedCases(),
                "所有拒答用例都必须拒对——编造答案是 RAG 最严重的缺陷");
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String flat = s.replaceAll("\\s+", " ");
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }
}
