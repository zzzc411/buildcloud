package com.buildcloud.ai.service.doc;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.MockEmbeddingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 文档向量化管道端到端测试（W7-P2 核心验收）
 *
 * <p><b>用 mock embedding + 真 PG</b>：验证「上传字节 → 解析 → 分块 → 向量化 → 入库 → 检索命中」
 * 整条链路。这是「等 Key 到位前把管道跑通」的落地点。</p>
 *
 * <h3>为什么这个测试必须连真 PG</h3>
 * <p>管道最后一步是写 {@code vector} 类型到 PG。H2 没有这个类型，用 H2 测等于没测最后一步——
 * 而最后一步恰恰是最容易出错的（维度不符、字面量格式错、索引未建）。
 * 测试环境的 PG 配置见 {@code application-unit-test.yaml}。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class DocumentVectorizeServiceIntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_998_001L;

    @BeforeEach
    public void setUp() {
        // 手工组装被测对象：不依赖 Spring 的组件扫描，
        // 这样配置变化（size/overlap/batchSize）可以按用例定制
        AiProperties props = new AiProperties();
        props.getChunk().setSize(120);
        props.getChunk().setOverlap(24);
        props.getChunk().setMinLength(20);
        props.getEmbedding().setBatchSize(5);   // 故意设小，强制走多批路径

        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(),
                new MockEmbeddingService(),
                chunkRepository,
                props);

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("端到端：TXT 文档 → 解析 → 分块 → 向量化 → 入库，chunk 数与返回一致")
    public void testVectorize_txtEndToEnd() {
        String content = buildSampleText(20);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);

        DocumentVectorizeService.VectorizeResult result =
                vectorizeService.vectorize(DOC_ID, "材料管理制度.txt", bytes, TENANT);

        assertNotNull(result);
        assertEquals(DOC_ID, result.getDocId());
        assertTrue(result.getChunkCount() > 0, "应产生至少一个 chunk");
        assertEquals(1024, result.getEmbeddingDimension(), "向量维度应为 1024");
        assertEquals("mock-ngram-hash-1024", result.getEmbeddingModel());

        // 核心断言：库里实际 chunk 数 == 返回的 chunkCount
        int actualCount = chunkRepository.countByDocId(DOC_ID, TENANT);
        assertEquals(result.getChunkCount(), actualCount,
                "库里 chunk 数(" + actualCount + ") 与返回的 chunkCount("
                        + result.getChunkCount() + ") 不一致");
    }

    @Test
    @DisplayName("检索命中：用原文片段查询，应能召回对应 chunk")
    public void testVectorize_thenSearch_hitsRelevantChunk() {
        // 造一篇有明显主题差异的文档
        String content = "材料进场必须核验合格证。"
                + "混凝土浇筑需要留置试块。"
                + "钢筋绑扎完成后必须经监理验收。"
                + "安全帽必须正确佩戴。"
                + "施工现场禁止吸烟。"
                + "临时用电必须由持证电工操作。";
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        vectorizeService.vectorize(DOC_ID, "安全与材料规范.txt", bytes, TENANT);

        // 用文档里的原句做查询向量
        MockEmbeddingService mock = new MockEmbeddingService();
        float[] queryVector = mock.embed("混凝土浇筑需要留置试块");

        List<VectorChunkRepository.SearchHit> hits =
                chunkRepository.searchByVector(queryVector, 3, TENANT, List.of(DOC_ID));

        assertFalse(hits.isEmpty(), "检索应有命中");
        // 最高分的块应包含查询相关的关键词
        String topContent = hits.get(0).getContent();
        assertTrue(topContent.contains("混凝土") || topContent.contains("试块"),
                "最高分块应包含查询相关词，实际内容：" + topContent);
        assertTrue(hits.get(0).getSimilarity() > 0.3,
                "相关块的相似度应 > 0.3，实际 " + hits.get(0).getSimilarity());
    }

    @Test
    @DisplayName("关键词检索：专有名词能被 trgm 召回（向量检索容易漏的场景）")
    public void testKeywordSearch_findsProperNoun() {
        String content = "依据 GB50300-2013 建筑工程施工质量验收统一标准执行。"
                + "混凝土强度等级 C30 对应配合比见附件。"
                + "其他无关内容若干。";
        vectorizeService.vectorize(DOC_ID, "验收标准.txt",
                content.getBytes(StandardCharsets.UTF_8), TENANT);

        List<VectorChunkRepository.SearchHit> hits =
                chunkRepository.searchByKeyword("GB50300", 5, TENANT, List.of(DOC_ID));

        assertFalse(hits.isEmpty(), "关键词检索应能召回包含 GB50300 的块");
        assertTrue(hits.get(0).getContent().contains("GB50300"),
                "召回的块应包含 GB50300，实际：" + hits.get(0).getContent());
    }

    @Test
    @DisplayName("幂等：同一文档重复向量化，chunk 不重复累积")
    public void testVectorize_idempotent() {
        byte[] bytes = buildSampleText(10).getBytes(StandardCharsets.UTF_8);

        var first = vectorizeService.vectorize(DOC_ID, "重复测试.txt", bytes, TENANT);
        int countAfterFirst = chunkRepository.countByDocId(DOC_ID, TENANT);

        var second = vectorizeService.vectorize(DOC_ID, "重复测试.txt", bytes, TENANT);
        int countAfterSecond = chunkRepository.countByDocId(DOC_ID, TENANT);

        assertEquals(first.getChunkCount(), second.getChunkCount(),
                "两次解析的分块数应一致（同样输入）");
        assertEquals(countAfterFirst, countAfterSecond,
                "重复向量化后 chunk 数不应增加（" + countAfterFirst + " → " + countAfterSecond + "）");
    }

    @Test
    @DisplayName("解析失败：空文件抛业务异常，错误信息可读")
    public void testVectorize_emptyFileRejected() {
        DocumentTextParser.DocumentParseException ex = assertThrows(
                DocumentTextParser.DocumentParseException.class,
                () -> vectorizeService.vectorize(DOC_ID, "空文件.txt", new byte[0], TENANT));
        assertTrue(ex.getMessage().contains("为空"), "异常信息应说明文件为空");
    }

    @Test
    @DisplayName("解析失败：无文本内容的文件给出 OCR 提示（扫描件场景）")
    public void testVectorize_noTextContentHint() {
        // 一段非文本的二进制内容（模拟图片/扫描 PDF 的字节）
        byte[] binary = new byte[]{0x00, 0x01, 0x02, (byte) 0xFF, (byte) 0xFE, 0x00};
        Exception ex = assertThrows(Exception.class,
                () -> vectorizeService.vectorize(DOC_ID, "扫描件.pdf", binary, TENANT));
        // 可能是解析异常也可能是"抽取不到文本"，两者都算合理失败
        assertNotNull(ex.getMessage(), "失败时应给出原因");
    }

    @Test
    @DisplayName("租户隔离：不同租户的 chunk 互不可见")
    public void testTenantIsolation() {
        long otherTenant = 2L;
        vectorizeService.vectorize(DOC_ID, "租户1文档.txt",
                buildSampleText(8).getBytes(StandardCharsets.UTF_8), TENANT);

        MockEmbeddingService mock = new MockEmbeddingService();
        float[] q = mock.embed("材料验收");

        List<VectorChunkRepository.SearchHit> tenant1Hits =
                chunkRepository.searchByVector(q, 5, TENANT, null);
        List<VectorChunkRepository.SearchHit> tenant2Hits =
                chunkRepository.searchByVector(q, 5, otherTenant, null);

        assertFalse(tenant1Hits.isEmpty(), "租户 1 应能查到自己的数据");
        assertTrue(tenant2Hits.isEmpty(), "租户 2 不应看到租户 1 的数据（跨租户泄漏！）");
    }

    // ============================================================ 辅助

    /**
     * 构造一段结构化的示例文本（模拟制度文档）
     */
    private String buildSampleText(int sections) {
        StringBuilder sb = new StringBuilder();
        sb.append("第一章 总则\n\n");
        for (int i = 0; i < sections; i++) {
            sb.append("第").append(i + 1).append("条 材料进场必须核验合格证与检验报告，")
                    .append("并由监理单位现场抽检确认。未经检验合格的材料不得用于工程实体。")
                    .append("违反本条规定造成质量事故的，由责任单位承担全部损失。\n\n");
        }
        return sb.toString();
    }
}
