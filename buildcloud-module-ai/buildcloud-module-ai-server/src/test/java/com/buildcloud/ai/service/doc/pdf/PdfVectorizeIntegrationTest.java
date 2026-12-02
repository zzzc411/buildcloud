package com.buildcloud.ai.service.doc.pdf;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PDF → 知识库端到端测试（W8，plan-sp-rag-optimization P9）
 *
 * <h3>验证完整链路</h3>
 * <pre>
 *   PDF 文件
 *     → ① PdfParseDispatcher（PDFBox 快 → 内容分析 → MinerU 兜底）
 *     → ② MarkdownTableFlattener（表格 → 语义句子）
 *     → ③ TextChunker（分块）
 *     → ④ 千问 embedding
 *     → ⑤ PG 向量库入库
 *     → ⑥ 检索验证（表格内容能被查出来）
 * </pre>
 *
 * <h3>这是「系统支持 PDF」的最终证据</h3>
 * <p>只有解析能力不够——必须证明 **PDF 里的表格数值能被语义检索命中**，
 * 才算真正打通。这也是 RAG 场景下表格处理的难点。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class PdfVectorizeIntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;
    private QwenEmbeddingService embeddingService;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_984_001L;

    private static final Path GENERATED_PDF =
            Paths.get("D:/project/buildcloud/data/sample-docs/generated-tables.pdf");

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过（设 BC_TEST_REAL_AI=true 才执行；需真实 embedding）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：未注入 DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(Files.exists(GENERATED_PDF),
                "跳过：测试 PDF 不存在（先跑 TableRecognitionTest#testGenerated 生成）");

        props = new AiProperties();
        props.getChunk().setSize(300);
        props.getChunk().setOverlap(50);
        props.getChunk().setMinLength(20);
        props.getEmbedding().setProvider("qwen");
        props.getEmbedding().setModel("qwen3.7-text-embedding-flash");
        props.getEmbedding().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getEmbedding().setApiKey(apiKey);
        props.getEmbedding().setDimension(1024);
        props.getEmbedding().setBatchSize(10);

        ObjectMapper mapper = new ObjectMapper();
        embeddingService = new QwenEmbeddingService(props, mapper);
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        // 显式组装（使用完整构造器，保证 PDF 链路生效）
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(), embeddingService, chunkRepository, props,
                new PdfParseDispatcher(new PdfBoxPdfParser(), new MinerUPdfParser(),
                        new PdfContentAnalyzer()),
                new MarkdownTableFlattener());

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("端到端：PDF → 解析 → 表格展开 → 分块 → 向量化 → 入库")
    public void testPdfToVectorStore() throws Exception {
        byte[] content = Files.readAllBytes(GENERATED_PDF);

        long start = System.currentTimeMillis();
        var result = vectorizeService.vectorize(DOC_ID, "generated-tables.pdf", content, TENANT);
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("\n========== PDF → 知识库 端到端 ==========");
        System.out.printf("文件: %s (%.1f KB)%n", GENERATED_PDF.getFileName(),
                content.length / 1024.0);
        System.out.println("总耗时: " + elapsed + "ms");
        System.out.println("\n---------- 处理结果 ----------");
        System.out.println("PDF 解析器: " + result.getPdfParser());
        System.out.println("PDF 质量: " + result.getPdfQuality());
        System.out.println("识别表格数: " + result.getPdfTableCount());
        System.out.println("展开表格数: " + result.getFlattenedTableCount());
        System.out.println("展开句子数: " + result.getFlattenedRows());
        System.out.println("字符数: " + result.getCharCount());
        System.out.println("分块数: " + result.getChunkCount());
        System.out.println("向量维度: " + result.getEmbeddingDimension());
        System.out.println("向量模型: " + result.getEmbeddingModel());

        // 核心断言
        assertNotNull(result.getPdfParser(), "应记录 PDF 解析器");
        assertTrue(result.getChunkCount() > 0, "应产生分块");
        assertEquals(result.getChunkCount(), chunkRepository.countByDocId(DOC_ID, TENANT),
                "入库 chunk 数应与返回一致");

        // 如果有表格，应被展开
        if (result.getPdfTableCount() != null && result.getPdfTableCount() > 0) {
            System.out.printf("✅ 识别 %d 个表格，展开 %d 句%n",
                    result.getPdfTableCount(),
                    result.getFlattenedRows() == null ? 0 : result.getFlattenedRows());
            assertTrue(result.getFlattenedTableCount() != null && result.getFlattenedTableCount() > 0,
                    "识别到表格时应展开成语义句子");
        }
    }

    @Test
    @DisplayName("<b>关键验证</b>：PDF 表格里的数值能被语义检索命中")
    public void testPdfTableContentRetrievable() throws Exception {
        byte[] content = Files.readAllBytes(GENERATED_PDF);
        var result = vectorizeService.vectorize(DOC_ID, "generated-tables.pdf", content, TENANT);

        System.out.println("\n========== 表格内容可检索性 ==========");
        System.out.println("入库: " + result.getChunkCount() + " chunk");

        // 用表格里的具体数值提问（这是 PDF 解析的价值所在）
        List<String[]> queries = List.of(
                new String[]{"水泥的复检批量是多少？", "200"},
                new String[]{"钢筋复检要多少吨为一批？", "60"},
                new String[]{"防水卷材多少卷为一批？", "1000"},
                new String[]{"混凝土养护最少多少天？", "7"}
        );

        int hitCount = 0;
        for (String[] q : queries) {
            String question = q[0];
            String expectedValue = q[1];

            float[] vec = embeddingService.embed(question);
            List<VectorChunkRepository.SearchHit> hits =
                    chunkRepository.searchByVector(vec, 5, TENANT, List.of(DOC_ID));

            boolean found = hits.stream()
                    .anyMatch(h -> h.getContent() != null && h.getContent().contains(expectedValue));
            if (found) {
                hitCount++;
            }

            System.out.printf("%n问题: %s%n  期望数值: %s → %s%n",
                    question, expectedValue, found ? "✅ 命中" : "❌ 未命中");
            if (!hits.isEmpty()) {
                String top = hits.get(0).getContent();
                System.out.printf("  Top1 (%.4f): %s%n", hits.get(0).getSimilarity(),
                        top.length() > 100 ? top.substring(0, 100) + "..." : top);
            }
        }

        System.out.printf("%n命中率: %d/%d%n", hitCount, queries.size());

        // 核心断言：至少一半的表格数值问题能被检索到
        assertTrue(hitCount >= queries.size() / 2,
                String.format("表格数值检索命中率过低（%d/%d）——"
                        + "说明表格展开或向量化有问题", hitCount, queries.size()));
    }

    @Test
    @DisplayName("表格展开质量：抽查展开后的语义句子")
    public void testFlattendSentencesQuality() throws Exception {
        byte[] content = Files.readAllBytes(GENERATED_PDF);
        vectorizeService.vectorize(DOC_ID, "generated-tables.pdf", content, TENANT);

        // 从向量库取出所有 chunk，找出被展开的表格句子
        var allChunks = chunkRepository.searchByVector(
                embeddingService.embed("材料复检批量"), 20, TENANT, List.of(DOC_ID));

        System.out.println("\n========== 展开后的表格句子样本 ==========");
        int shown = 0;
        for (var hit : allChunks) {
            String c = hit.getContent();
            // 展开的句子特征：包含「为」字连接，且提到表格
            if (c != null && (c.contains("复检批量为") || c.contains("检验项目为")
                    || c.contains("养护时间") || c.contains("允许偏差"))) {
                System.out.printf("  [%.3f] %s%n", hit.getSimilarity(),
                        c.length() > 150 ? c.substring(0, 150) + "..." : c);
                shown++;
                if (shown >= 5) {
                    break;
                }
            }
        }
        if (shown == 0) {
            System.out.println("  （未找到明显的展开句子，可能表格被合并到其他 chunk）");
        }
        System.out.println();

        assertFalse(allChunks.isEmpty(), "应有检索结果");
    }

    @Test
    @DisplayName("幂等：同一 PDF 重复入库不累积")
    public void testIdempotent() throws Exception {
        byte[] content = Files.readAllBytes(GENERATED_PDF);

        var first = vectorizeService.vectorize(DOC_ID, "generated-tables.pdf", content, TENANT);
        int countAfterFirst = chunkRepository.countByDocId(DOC_ID, TENANT);

        var second = vectorizeService.vectorize(DOC_ID, "generated-tables.pdf", content, TENANT);
        int countAfterSecond = chunkRepository.countByDocId(DOC_ID, TENANT);

        System.out.printf("%n幂等验证: 第一次 %d chunk，第二次 %d chunk（库里 %d → %d）%n",
                first.getChunkCount(), second.getChunkCount(), countAfterFirst, countAfterSecond);

        assertEquals(countAfterFirst, countAfterSecond, "重复入库不应累积 chunk");
        assertEquals(first.getChunkCount(), second.getChunkCount(), "同样输入分块数应一致");
    }

    @Test
    @DisplayName("真实国标 PDF：字体损坏场景的降级链端到端")
    public void testRealDamagedPdf() throws Exception {
        Path gb = Paths.get("D:/project/buildcloud/data/sample-docs/GB50204-2015.pdf");
        Assumptions.assumeTrue(Files.exists(gb), "跳过：GB50204 样本不存在");

        byte[] content = Files.readAllBytes(gb);
        long docId = DOC_ID + 1;
        chunkRepository.deleteByDocId(docId, TENANT);

        long start = System.currentTimeMillis();
        var result = vectorizeService.vectorize(docId, "GB50204-2015.pdf", content, TENANT);
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("\n========== 真实损坏 PDF 端到端 ==========");
        System.out.printf("文件: %.1f MB，耗时 %dms%n", content.length / 1024.0 / 1024.0, elapsed);
        System.out.println("解析器: " + result.getPdfParser());
        System.out.println("质量: " + result.getPdfQuality());
        System.out.println("表格数: " + result.getPdfTableCount());
        System.out.println("字符数: " + result.getCharCount());
        System.out.println("分块数: " + result.getChunkCount());
        System.out.println("展开句子: " + result.getFlattenedRows());

        assertNotNull(result.getPdfParser());
        assertTrue(result.getChunkCount() > 0, "应能处理并入库");

        chunkRepository.deleteByDocId(docId, TENANT);
    }
}
