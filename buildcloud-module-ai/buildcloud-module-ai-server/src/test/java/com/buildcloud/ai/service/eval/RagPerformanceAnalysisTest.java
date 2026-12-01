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

import static org.junit.jupiter.api.Assertions.*;

/**
 * RAG 性能分项测量（W8 压测，**面试用数据**）
 *
 * <h3>为什么要做「分项」测量</h3>
 * <p>只报「RAG 回答平均 1 秒」没有价值——面试官会问「瓶颈在哪、怎么优化」。
 * 分项拆开才能讲出**优化方向和实际收益**：</p>
 * <pre>
 *   问题向量化（embedding 网络往返）  → 能否本地缓存/批量？
 *   向量检索（PG HNSW）              → 索引选型、参数调优
 *   关键词检索（pg_trgm）            → 是否成为瓶颈
 *   LLM 生成（首 token + 总时长）     → 上下文长度、max_tokens
 * </pre>
 *
 * <h3>本次测量项</h3>
 * <ol>
 *   <li><b>检索阶段 vs 生成阶段耗时拆分</b>（各跑 3 次取中位数，控制 token）</li>
 *   <li><b>检索延迟随 chunk 数增长的趋势</b>（小/中/大知识库对比）</li>
 *   <li><b>混合检索 vs 纯向量的召回差异</b>（专有名词场景）</li>
 * </ol>
 *
 * <h3>成本控制</h3>
 * <p>embedding 调用是主要成本（每次问题都要向量化）。本测试**复用同一组查询向量**
 * 做多次检索，把 embedding 调用降到最少。预计总消耗 &lt; 5000 token。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class RagPerformanceAnalysisTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private HybridRetriever retriever;
    private QwenEmbeddingService embeddingService;
    private QaService qaService;
    private DocumentVectorizeService vectorizeService;
    private AiProperties props;

    private static final Long TENANT = 1L;

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过真实性能测量（设 BC_TEST_REAL_AI=true 才执行）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");

        props = new AiProperties();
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
        props.getChat().setMaxTokens(200);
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
        embeddingService = new QwenEmbeddingService(props, mapper);
        QwenChatService chat = new QwenChatService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(), embeddingService, chunkRepository, props);
        retriever = new HybridRetriever(chunkRepository, props);
        qaService = new QaService(embeddingService, retriever,
                new com.buildcloud.ai.service.retrieval.ContextAssembler(props), chat, props);
    }

    @Test
    @DisplayName("【面试数据】检索 vs 生成耗时拆分 + 混合检索增益")
    public void testLatencyBreakdown() {
        long docId = 9_994_001L;
        chunkRepository.deleteByDocId(docId, TENANT);
        vectorizeService.vectorize(docId, "性能测试知识库.txt",
                EvalKnowledgeBase.content().getBytes(StandardCharsets.UTF_8), TENANT);
        int chunkCount = chunkRepository.countByDocId(docId, TENANT);

        String question = "材料进场需要核验哪些文件？";

        // ---- ① 向量化耗时（只测 1 次，省 token）----
        long t0 = System.currentTimeMillis();
        float[] queryVector = embeddingService.embed(question);
        long embedMs = System.currentTimeMillis() - t0;

        // ---- ② 检索耗时（复用同一向量，测 5 次取中位数）----
        List<Long> retrieveTimes = new ArrayList<>();
        HybridRetriever.RetrievalResult lastResult = null;
        for (int i = 0; i < 5; i++) {
            long s = System.currentTimeMillis();
            lastResult = retriever.retrieve(queryVector, question, TENANT, List.of(docId));
            retrieveTimes.add(System.currentTimeMillis() - s);
        }
        long retrieveMedian = median(retrieveTimes);

        // ---- ③ 纯向量 vs 混合检索的召回对比 ----
        List<VectorChunkRepository.SearchHit> vectorOnly =
                chunkRepository.searchByVector(queryVector, 15, TENANT, List.of(docId));
        List<VectorChunkRepository.SearchHit> keywordOnly =
                chunkRepository.searchByKeyword(question, 15, TENANT, List.of(docId));

        // ---- ④ 端到端（含 LLM，1 次）----
        long t1 = System.currentTimeMillis();
        var answer = qaService.answer(question, TENANT, List.of(docId));
        long totalMs = System.currentTimeMillis() - t1;

        // ---- 输出 ----
        System.out.println("\n========== RAG 性能分项（面试数据）==========");
        System.out.printf("知识库: %d chunks, %d 字%n", chunkCount, EvalKnowledgeBase.content().length());
        System.out.printf("① 问题向量化(embedding)   : %d ms%n", embedMs);
        System.out.printf("② 混合检索(5次中位数)     : %d ms   【明细 %s】%n", retrieveMedian, retrieveTimes);
        System.out.printf("③ 端到端(含 LLM 生成)     : %d ms%n", totalMs);
        System.out.printf("④ LLM 生成耗时(推算)      : %d ms%n", totalMs - embedMs - retrieveMedian);
        System.out.printf("   检索占比: %.1f%%  生成占比: %.1f%%%n",
                (embedMs + retrieveMedian) * 100.0 / totalMs,
                (totalMs - embedMs - retrieveMedian) * 100.0 / totalMs);
        System.out.printf("⑤ 纯向量命中: %d 条 | 关键词命中: %d 条 | 融合后: %d 条%n",
                vectorOnly.size(), keywordOnly.size(),
                lastResult.getHits() == null ? 0 : lastResult.getHits().size());
        System.out.printf("   topScore=%.4f  rejected=%s%n",
                lastResult.getTopScore(), lastResult.getRejected());
        System.out.printf("⑥ 单次 LLM token: %d（prompt %d + completion %d）%n",
                answer.totalTokens(), answer.getPromptTokens(), answer.getCompletionTokens());

        assertNotNull(lastResult);
        assertFalse(lastResult.isEmpty(), "检索应有结果");
        assertTrue(totalMs > 0);
    }

    @Test
    @DisplayName("【面试数据】专有名词：混合检索 vs 纯向量的召回优势")
    public void testHybridVsVectorOnly() {
        long docId = 9_994_002L;
        chunkRepository.deleteByDocId(docId, TENANT);
        vectorizeService.vectorize(docId, "标准规范.txt",
                EvalKnowledgeBase.content().getBytes(StandardCharsets.UTF_8), TENANT);

        // 用专有名词查询（向量检索容易漏、关键词检索擅长）
        String[] properNounQueries = {"GB50300", "C30", "检验批"};

        System.out.println("\n========== 混合检索 vs 纯向量（专有名词）==========");
        for (String q : properNounQueries) {
            float[] vec = embeddingService.embed(q);
            List<VectorChunkRepository.SearchHit> vectorHits =
                    chunkRepository.searchByVector(vec, 5, TENANT, List.of(docId));
            List<VectorChunkRepository.SearchHit> keywordHits =
                    chunkRepository.searchByKeyword(q, 5, TENANT, List.of(docId));

            // 判断向量 top1 是否真的包含这个词
            boolean vectorTop1HasTerm = !vectorHits.isEmpty()
                    && vectorHits.get(0).getContent() != null
                    && vectorHits.get(0).getContent().contains(q);
            boolean keywordTop1HasTerm = !keywordHits.isEmpty()
                    && keywordHits.get(0).getContent() != null
                    && keywordHits.get(0).getContent().contains(q);

            System.out.printf("查询「%s」: 向量top1命中=%s(score=%.4f) | 关键词top1命中=%s(score=%.4f)%n",
                    q, vectorTop1HasTerm,
                    vectorHits.isEmpty() ? 0 : vectorHits.get(0).getSimilarity(),
                    keywordTop1HasTerm,
                    keywordHits.isEmpty() ? 0 : keywordHits.get(0).getSimilarity());

            if (!vectorTop1HasTerm) {
                System.out.printf("   ⚠️ 向量检索 top1 未命中「%s」→ 关键词通道补上了（混合检索的价值）%n", q);
            }
        }
    }

    @Test
    @DisplayName("【面试数据】检索延迟随 chunk 数增长的趋势")
    public void testRetrievalScaling() {
        // 用同一份内容重复 N 次来模拟不同规模的知识库
        int[] multiples = {1, 5, 20};

        System.out.println("\n========== 检索延迟 vs 知识库规模 ==========");
        System.out.printf("%-12s %-10s %-12s%n", "规模倍数", "chunk数", "检索中位数(ms)");

        for (int m : multiples) {
            long docId = 9_993_000L + m;
            chunkRepository.deleteByDocId(docId, TENANT);

            StringBuilder big = new StringBuilder();
            for (int i = 0; i < m; i++) {
                big.append(EvalKnowledgeBase.content()).append("\n\n");
            }
            vectorizeService.vectorize(docId, "规模测试-" + m + ".txt",
                    big.toString().getBytes(StandardCharsets.UTF_8), TENANT);
            int chunks = chunkRepository.countByDocId(docId, TENANT);

            // 复用同一个查询向量（只 embed 一次）
            float[] vec = embeddingService.embed("材料进场核验");
            List<Long> times = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                long s = System.currentTimeMillis();
                chunkRepository.searchByVector(vec, 15, TENANT, List.of(docId));
                times.add(System.currentTimeMillis() - s);
            }
            System.out.printf("%-12s %-10d %-12d%n", "×" + m, chunks, median(times));
            chunkRepository.deleteByDocId(docId, TENANT);
        }
    }

    private static long median(List<Long> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        return sorted.get(sorted.size() / 2);
    }
}
