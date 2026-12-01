package com.buildcloud.ai.service.qa;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.chat.QwenChatService;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.QwenEmbeddingService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * RAG 真链路端到端验证（W7，**真实调用千问 embedding + qwen-flash，会产生少量费用**）
 *
 * <h3>这是整个 W7 最有说服力的一个测试</h3>
 * <p>mock 测试证明了「管道通」，本测试证明「**真模型下也通**」——两者缺一不可。
 * 它跑的是完整链路：文档 → 真实向量化 → PG 入库 → 真实检索 → 真实 LLM → 带引用回答。</p>
 *
 * <h3>成本控制（务必看）</h3>
 * <ul>
 *   <li><b>默认跳过</b>：只有设 {@code BC_TEST_REAL_AI=true} 才跑；</li>
 *   <li><b>知识库极小</b>：只 1 段 ~120 字的文本 → 2~3 个 chunk → embedding ≈ 100 token；</li>
 *   <li><b>只问 1 个问题</b>，max_tokens 限制在 200 → 单次 chat ≈ 500 token；</li>
 *   <li>整个测试总消耗 ≈ <b>600 token</b>（embedding 0.000125 元/千 + chat 免费额度）。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class QaServiceRealIntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private QaService qaService;
    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_996_001L;
    private static final String API_KEY_ENV = "DASHSCOPE_API_KEY";

    @BeforeEach
    public void setUp() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("BC_TEST_REAL_AI")),
                "跳过真实 AI 调用（设 BC_TEST_REAL_AI=true 才执行，会产生少量费用）");
        String apiKey = System.getenv(API_KEY_ENV);
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：未注入 " + API_KEY_ENV);

        AiProperties props = new AiProperties();
        props.getChunk().setSize(200);
        props.getChunk().setOverlap(40);
        props.getChunk().setMinLength(20);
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
        // 【关键】max_tokens 压到 200，防止模型长篇大论烧 token
        props.getChat().setMaxTokens(200);
        props.getChat().setTimeoutSeconds(60);
        props.getRetrieval().setVectorTopK(10);
        props.getRetrieval().setKeywordTopK(10);
        props.getRetrieval().setFinalTopK(3);
        // 真实 embedding 的相似度分布比 mock 高得多，阈值要相应提高
        // （这正是 L2-34 的实践：阈值必须按模型标定）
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

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("真链路：真实向量化 → PG → 真实检索 → qwen-flash 回答（带引用）")
    public void testRealRagEndToEnd() {
        // 极小知识库：1 段 120 字（约 2 个 chunk，embedding ≈ 100 token）
        String knowledge = "材料进场验收规定：所有进场材料必须核验产品合格证、"
                + "出厂检验报告和第三方检测报告，并由监理工程师现场抽检确认。"
                + "未经检验或检验不合格的材料一律不得用于工程实体。";

        DocumentVectorizeService.VectorizeResult vecResult = vectorizeService.vectorize(
                DOC_ID, "材料验收规定.txt", knowledge.getBytes(StandardCharsets.UTF_8), TENANT);
        System.out.printf("[真链路] 向量化完成 chunks=%d model=%s dim=%d%n",
                vecResult.getChunkCount(), vecResult.getEmbeddingModel(), vecResult.getEmbeddingDimension());
        assertTrue(vecResult.getChunkCount() >= 1);

        // 只问 1 个问题
        QaAnswer answer = qaService.answer("材料进场需要核验哪些文件？", TENANT, List.of(DOC_ID));

        System.out.printf("[真链路] 回答=%s%n", answer.getContent());
        System.out.printf("[真链路] rejected=%s refs=%d tokens=%d latency=%dms model=%s%n",
                answer.getRejected(),
                answer.getReferences() == null ? 0 : answer.getReferences().size(),
                answer.totalTokens(), answer.getLatencyMs(), answer.getModel());

        assertNotNull(answer.getContent());
        assertFalse(answer.getContent().isBlank(), "真实模型应返回内容");
        assertFalse(Boolean.TRUE.equals(answer.getRejected()), "问题与资料高度相关，不应拒答");
        assertFalse(answer.getReferences().isEmpty(), "应有引用（真实检索的结果）");
        assertEquals("qwen-flash", answer.getModel(), "应记录真实模型名");
        assertTrue(answer.totalTokens() > 0, "应回填真实 usage");

        // 回答应包含资料里的关键信息（不要求逐字，要求语义命中）
        String content = answer.getContent();
        boolean mentionsKeyInfo = content.contains("合格证") || content.contains("检验")
                || content.contains("检测报告");
        assertTrue(mentionsKeyInfo, "回答应包含资料中的关键信息，实际：" + content);

        // 引用应带真实 chunkId
        assertNotNull(answer.getReferences().get(0).getChunkId());
        System.out.printf("[真链路] 引用 1: chunkId=%d score=%.4f snippet=%s%n",
                answer.getReferences().get(0).getChunkId(),
                answer.getReferences().get(0).getScore(),
                answer.getReferences().get(0).getSnippet());
    }

    @Test
    @DisplayName("真链路流式：真实 SSE 分片输出")
    public void testRealRagStream() {
        String knowledge = "混凝土养护规定：混凝土浇筑完成后应在 12 小时内开始养护，"
                + "养护时间不少于 7 天，掺缓凝剂或有抗渗要求的不少于 14 天。";
        vectorizeService.vectorize(DOC_ID, "混凝土养护.txt",
                knowledge.getBytes(StandardCharsets.UTF_8), TENANT);

        List<String> deltas = new ArrayList<>();
        List<QaService.StreamResult> results = new ArrayList<>();

        qaService.answerStream("混凝土要养护多久？", TENANT, List.of(DOC_ID),
                deltas::add, results::add);

        String full = String.join("", deltas);
        System.out.printf("[真链路流式] 分片数=%d 总长度=%d%n", deltas.size(), full.length());
        System.out.printf("[真链路流式] 完整文本=%s%n", full);
        System.out.printf("[真链路流式] refs=%d tokens=%d%n",
                results.get(0).getReferences().size(),
                results.get(0).getPromptTokens() + results.get(0).getCompletionTokens());

        assertFalse(deltas.isEmpty(), "应收到流式分片");
        assertTrue(deltas.size() > 1, "真实流式应有多个分片，实际 " + deltas.size());
        assertEquals(1, results.size());
        assertFalse(results.get(0).getReferences().isEmpty());
        assertTrue(full.contains("7") || full.contains("七") || full.contains("养护"),
                "回答应涉及养护时间，实际：" + full);
    }

    @Test
    @DisplayName("真链路拒答：无关问题被真实模型拒答（防幻觉）")
    public void testRealRagReject() {
        String knowledge = "安全生产规定：进入施工现场必须正确佩戴安全帽。";
        vectorizeService.vectorize(DOC_ID, "安全规定.txt",
                knowledge.getBytes(StandardCharsets.UTF_8), TENANT);

        QaAnswer answer = qaService.answer("请推荐几家好吃的餐厅", TENANT, List.of(DOC_ID));

        System.out.printf("[真链路拒答] rejected=%s content=%s refs=%d%n",
                answer.getRejected(), answer.getContent(),
                answer.getReferences() == null ? 0 : answer.getReferences().size());

        // 可能走「检索阈值拒答」也可能走「模型自述无法回答」，两者都算正确行为
        boolean properlyRejected = Boolean.TRUE.equals(answer.getRejected())
                || answer.getContent().contains("无法回答")
                || answer.getContent().contains("没有相关")
                || answer.getContent().contains("资料中");
        assertTrue(properlyRejected,
                "无关问题应被拒答或明确说明资料不足，实际回答：" + answer.getContent());
    }
}
