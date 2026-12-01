package com.buildcloud.ai.service.eval;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.chunk.StructuredChunker;
import com.buildcloud.ai.service.doc.chunk.TextChunker;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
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
 * 分块策略对比实验（W8，plan-sp-rag-optimization P2 / E1）
 *
 * <h3>为什么这个实验价值最高</h3>
 * <p>分块是 RAG 的**上游**——块切错了，后面检索、rerank 再好也救不回来。
 * 而且本实验**全程零 LLM 成本**（只用 Recall/Hit/MRR/Precision），可以放心跑满 6 组。</p>
 *
 * <h3>实验设计（每次只改分块，其余全部固定）</h3>
 * <table>
 *   <tr><th>组</th><th>分块方式</th><th>child</th><th>parent</th><th>路径注入</th></tr>
 *   <tr><td>S0</td><td>旧 TextChunker（滑窗）</td><td>300+60</td><td>无</td><td>无</td></tr>
 *   <tr><td>S1</td><td>结构化分块（无父子，只取 child）</td><td>200</td><td>不建</td><td>无</td></tr>
 *   <tr><td>S2</td><td>结构化 + 路径注入</td><td>200</td><td>不建</td><td>有</td></tr>
 *   <tr><td><b>S3</b></td><td><b>结构化 + 注入 + 父子块</b></td><td>200</td><td>1200</td><td>有</td></tr>
 *   <tr><td>S4</td><td>S3 但更小 child</td><td>100</td><td>1200</td><td>有</td></tr>
 *   <tr><td>S5</td><td>S3 但更大 child</td><td>300</td><td>1200</td><td>有</td></tr>
 * </table>
 *
 * <h3>关键：S3 的"父子块"如何体现在检索指标里</h3>
 * <p>检索阶段用 **child** 建向量（小块精准）。命中后，评测用的"内容"取
 * <b>child 内容 + 其 parent 内容</b>（模拟真实返回时回捞父块）。
 * 这样 Precision/Hit 才能反映「送到 LLM 的上下文质量」，而不是只看 child。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class ChunkStrategyExperimentTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private ExperimentRecorder recorder;
    private AiProperties props;

    private static final Long TENANT = 1L;
    /** 每个策略用独立 docId，避免互相覆盖 */
    private static final Long BASE_DOC_ID = 9_991_000L;

    private final List<String> reportLines = new ArrayList<>();

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行；本实验只调 embedding，不调 chat）");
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
        props.getRetrieval().setVectorWeight(0.7);
        props.getRetrieval().setKeywordWeight(0.3);
        props.getRetrieval().setRejectThreshold(0.35);
        props.getRetrieval().setNeighborExpand(false);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        recorder = new ExperimentRecorder(vectorDataSourceFactory, mapper);
    }

    @Test
    @DisplayName("【E1】6 组分块策略对比：Recall/Hit/MRR/Precision（零 LLM 成本）")
    public void testChunkStrategyComparison() {
        String content = EvalKnowledgeBaseV2.content();
        List<EvalModels.EvalCase> cases = EvalCaseSetV2.build().stream()
                .filter(c -> !c.isExpectRejected())   // 拒答题不参与检索指标
                .toList();

        Map<String, RetrievalMetrics.Aggregate> results = new LinkedHashMap<>();

        // ========== S0：旧滑窗基线 ==========
        results.put("S0-滑窗300+60", runConfig("S0", content, cases, false, 300, 60, false, 0));

        // ========== S1：结构化，不注入路径，无父子 ==========
        results.put("S1-结构化200", runConfig("S1", content, cases, true, 200, 0, false, 0));

        // ========== S2：结构化 + 路径注入，无父子 ==========
        results.put("S2-结构化200+注入", runConfig("S2", content, cases, true, 200, 0, true, 0));

        // ========== S3：完整方案（注入 + 父子块）==========
        results.put("S3-完整(200+父块1200)", runConfig("S3", content, cases, true, 200, 0, true, 1200));

        // ========== S4：S3 但 child=100 ==========
        results.put("S4-完整(child100)", runConfig("S4", content, cases, true, 100, 0, true, 1200));

        // ========== S5：S3 但 child=300 ==========
        results.put("S5-完整(child300)", runConfig("S5", content, cases, true, 300, 0, true, 1200));

        // ========== 输出对比表 ==========
        System.out.println("\n========== E1 分块策略对比 ==========");
        System.out.printf("%-24s %10s %10s %10s %10s%n",
                "配置", "Recall", "Hit@4", "MRR", "Precision@4");
        System.out.println("-".repeat(70));
        results.forEach((name, m) -> System.out.printf("%-24s %9.2f%% %9.2f%% %10.4f %11.2f%%%n",
                name, m.getRecall() * 100, m.getHit() * 100, m.getMrr(), m.getPrecision() * 100));

        // ========== 找出最优 ==========
        String bestName = results.entrySet().stream()
                .max((a, b) -> {
                    // 综合排序：先看 Hit，再看 Precision，再看 MRR
                    int c1 = Double.compare(a.getValue().getHit(), b.getValue().getHit());
                    if (c1 != 0) {
                        return c1;
                    }
                    int c2 = Double.compare(a.getValue().getPrecision(), b.getValue().getPrecision());
                    if (c2 != 0) {
                        return c2;
                    }
                    return Double.compare(a.getValue().getMrr(), b.getValue().getMrr());
                })
                .map(Map.Entry::getKey).orElse("N/A");

        RetrievalMetrics.Aggregate baseline = results.get("S0-滑窗300+60");
        RetrievalMetrics.Aggregate best = results.get(bestName);
        System.out.printf("%n最优配置: %s%n", bestName);
        System.out.printf("  相对基线 S0: Hit %+.2f%% / MRR %+.4f / Precision %+.2f%%%n",
                (best.getHit() - baseline.getHit()) * 100,
                best.getMrr() - baseline.getMrr(),
                (best.getPrecision() - baseline.getPrecision()) * 100);

        // ========== 记录到数据库 ==========
        Map<String, Object> baselineCfg = ExperimentRecorder.configSnapshot(
                props.getEmbedding().getModel(), 1024, 300, 60, 15, 15, 4, 0.7, 0.3, 0.35, "n/a");
        results.forEach((name, m) -> recorder.record("W8-E1-chunk-strategy", "chunk_strategy", name,
                baselineCfg, m, null, null, "E1 分块策略对比（零 LLM）"));

        // ========== 断言 ==========
        assertTrue(results.size() == 6, "应跑完 6 组");
        results.values().forEach(m -> {
            assertTrue(m.getApplicableCases() > 0, "每组都应有可统计的题");
            assertTrue(m.getRecall() > 0.5, "Recall 不应过低（说明向量化或检索有问题）");
        });
        // 结构化分块不应显著劣于滑窗（这是设计目标）
        RetrievalMetrics.Aggregate s3 = results.get("S3-完整(200+父块1200)");
        assertNotNull(s3);
        assertTrue(s3.getHit() >= baseline.getHit() - 0.1,
                String.format("S3 的 Hit(%.2f) 不应显著低于基线(%.2f)",
                        s3.getHit(), baseline.getHit()));
    }

    /**
     * 跑一组配置，返回检索指标
     *
     * @param tag          标签（用于 docId）
     * @param content      知识库正文
     * @param cases        评测用例
     * @param structured   是否用结构化分块
     * @param childSize    child 大小
     * @param overlap      滑窗 overlap（仅 structured=false 用）
     * @param injectPath   是否注入章节路径
     * @param parentSize   父块大小（0 = 不建父子）
     */
    private RetrievalMetrics.Aggregate runConfig(String tag, String content,
                                                 List<EvalModels.EvalCase> cases,
                                                 boolean structured, int childSize, int overlap,
                                                 boolean injectPath, int parentSize) {
        long docId = BASE_DOC_ID + Math.abs(tag.hashCode() % 900);
        chunkRepository.deleteByDocId(docId, TENANT);

        HybridRetriever retriever = new HybridRetriever(chunkRepository, props);
        List<RetrievalMetrics.CaseMetrics> metrics = new ArrayList<>();

        if (!structured) {
            // ---- 旧滑窗 ----
            TextChunker chunker = new TextChunker(childSize, overlap, 30);
            List<TextChunker.Chunk> chunks = chunker.split(content);
            insertChunks(docId, chunks.stream().map(TextChunker.Chunk::getContent).toList(), null);
            System.out.printf("[%s] 旧滑窗切出 %d 块%n", tag, chunks.size());
            evaluate(cases, retriever, docId, null, metrics);
        } else {
            // ---- 结构化 ----
            StructuredChunker chunker = new StructuredChunker(childSize,
                    parentSize > 0 ? parentSize : childSize * 3, 30, injectPath);
            StructuredChunker.SplitResult split = chunker.split(content);

            List<String> childTexts = split.getChildren().stream()
                    .map(StructuredChunker.Chunk::getContent).toList();
            // 父块映射：parentId → parent 内容（用于回捞）
            Map<Long, String> parentMap = new LinkedHashMap<>();
            if (parentSize > 0) {
                split.getParents().forEach(p -> parentMap.put(p.getId(), p.getContent()));
            }
            // child 与其 parent 的对应关系（本地评测用，不入库）
            Map<String, String> childToParent = new LinkedHashMap<>();
            for (var c : split.getChildren()) {
                childToParent.put(c.getContent(),
                        c.getParentId() == null ? null : parentMap.get(c.getParentId()));
            }

            insertChunks(docId, childTexts, null);
            System.out.printf("[%s] 结构化切出 %d 子块 / %d 父块（%s）%n",
                    tag, split.getChildren().size(), split.getParents().size(), split.summary());
            evaluate(cases, retriever, docId, parentSize > 0 ? childToParent : null, metrics);
        }
        return RetrievalMetrics.aggregate(metrics, props.getRetrieval().getFinalTopK());
    }

    /**
     * 对给定 docId 跑全部用例，收集指标
     *
     * @param childToParent 非 null 时表示要"回捞父块"（模拟真实返回）
     */
    private void evaluate(List<EvalModels.EvalCase> cases, HybridRetriever retriever,
                          long docId, Map<String, String> childToParent,
                          List<RetrievalMetrics.CaseMetrics> metrics) {
        for (EvalModels.EvalCase c : cases) {
            float[] vec = embeddingService.embed(c.getQuestion());
            HybridRetriever.RetrievalResult rr = retriever.retrieve(vec, c.getQuestion(), TENANT,
                    List.of(docId));

            // 构造"送给 LLM 的内容"：若开启父子块，则用 child + parent 合并
            List<String> rankedContents = new ArrayList<>();
            if (rr.getHits() != null) {
                for (HybridRetriever.FusedHit hit : rr.getHits()) {
                    String combined = hit.getContent();
                    if (childToParent != null) {
                        String parent = childToParent.get(hit.getContent());
                        if (parent != null && !parent.isBlank()) {
                            combined = hit.getContent() + "\n" + parent;
                        }
                    }
                    rankedContents.add(combined);
                }
            }
            metrics.add(RetrievalMetrics.computeCase(rankedContents,
                    c.getExpectedKeywords(), props.getRetrieval().getFinalTopK()));
        }
    }

    /** 批量写入 chunk（向量化 + 入库） */
    private void insertChunks(long docId, List<String> texts, String unused) {
        List<List<String>> batches = new ArrayList<>();
        int batchSize = 10;
        for (int i = 0; i < texts.size(); i += batchSize) {
            batches.add(texts.subList(i, Math.min(i + batchSize, texts.size())));
        }
        List<VectorChunkRepository.ChunkRow> rows = new ArrayList<>();
        long idSeq = System.currentTimeMillis();
        int idx = 0;
        for (List<String> batch : batches) {
            List<float[]> vecs = embeddingService.embedBatch(batch);
            for (int i = 0; i < batch.size(); i++) {
                String text = batch.get(i);
                rows.add(VectorChunkRepository.ChunkRow.builder()
                        .id(++idSeq)
                        .docId(docId)
                        .chunkIndex(idx++)
                        .content(text)
                        .embedding(vecs.get(i))
                        .charCount(text.length())
                        .tokenEstimate((int) Math.ceil(text.length() * 1.2))
                        .metadata("{}")
                        .tenantId(TENANT)
                        .build());
            }
        }
        chunkRepository.replaceChunks(docId, rows, TENANT);
    }
}
