package com.buildcloud.ai.service.qa;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.buildcloud.ai.service.chat.MockChatService;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.MockEmbeddingService;
import com.buildcloud.ai.service.retrieval.ContextAssembler;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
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
 * RAG 问答全链路端到端测试（W7-P3 核心验收）
 *
 * <p><b>用 mock embedding + mock LLM + 真 PG</b>：验证「入文档 → 提问 → 检索 → 组装 →
 * 生成 → 引用」整条链路。真模型接入后的行为差异只在两个 mock 里，管道本身不变。</p>
 *
 * <h3>为什么这个测试有价值</h3>
 * <p>它验证的正是「换模型不影响的部分」——检索融合、拒答判断、引用编号映射、token 预算、
 * 流式分片。这些是工程逻辑，也是线上出问题最多的地方（模型错了换一个就行，
 * 引用对不上号才是真 bug）。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class QaServiceIntegrationTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private QaService qaService;
    private DocumentVectorizeService vectorizeService;
    private VectorChunkRepository chunkRepository;
    private AiProperties props;

    private static final Long TENANT = 1L;
    private static final Long DOC_ID = 9_997_001L;

    @BeforeEach
    public void setUp() {
        props = new AiProperties();
        props.getChunk().setSize(100);
        props.getChunk().setOverlap(20);
        props.getChunk().setMinLength(15);
        props.getEmbedding().setBatchSize(5);
        props.getRetrieval().setVectorTopK(10);
        props.getRetrieval().setKeywordTopK(10);
        props.getRetrieval().setFinalTopK(3);
        // 拒答阈值必须与**当前 embedding 模型的分数分布**匹配，不能照搬默认值。
        //
        // 实测（W7-P3）：mock 的 n-gram 哈希投影产生的余弦相似度普遍偏低——
        // 「材料进场需要核验什么」对相关文档的融合分只有 **0.1998**，
        // 而真实 embedding 模型（如千问/OpenAI）对相关内容的余弦通常在 0.6~0.9。
        // 若沿用默认的 0.35，mock 环境下所有问题都会被误判为拒答。
        //
        // 这正说明：**换 embedding 模型必须重调拒答阈值**（Phase 5 要把它作为实验项），
        // 阈值不是超参数里可以"抄一个"的东西，它由分数分布决定。
        // 拒答阈值：**mock 环境下取 0.42，仅用于验证「阈值机制」本身能生效**。
        //
        // 实测分数分布（W7-P3，归一化后的融合分）：
        //   相关问题「材料进场需要核验什么」  → topScore = 0.4571
        //   无关问题「今天北京天气怎么样」    → topScore = 0.3737
        // 两者只差 0.08——**这是 mock embedding 的固有缺陷**：字面 n-gram 哈希对任何
        // 中文文本都会给出 0.35 左右的基线相似度（总有零散字重叠），无法像真实语义模型
        // 那样把「天气」和「材料验收」拉开到 0.1 vs 0.9 的量级。
        //
        // 结论（必须记住）：**mock 能验证管道，但不能验证语义判别力**。
        // 真实阈值必须在接入千问/DeepSeek 后用评测集标定（Phase 5 的实验项之一）。
        props.getRetrieval().setRejectThreshold(0.42);
        props.getRetrieval().setNeighborExpand(false);

        MockEmbeddingService embedding = new MockEmbeddingService();
        chunkRepository = new VectorChunkRepository(vectorDataSourceFactory);
        vectorizeService = new DocumentVectorizeService(
                new DocumentTextParser(), embedding, chunkRepository, props);
        HybridRetriever retriever = new HybridRetriever(chunkRepository, props);
        ContextAssembler assembler = new ContextAssembler(props);
        qaService = new QaService(embedding, retriever, assembler, new MockChatService(), props);

        chunkRepository.deleteByDocId(DOC_ID, TENANT);
    }

    @Test
    @DisplayName("端到端问答：有资料时能检索到并给出带引用的回答")
    public void testAnswer_withRelevantDocs() {
        uploadKnowledgeBase();

        QaAnswer answer = qaService.answer("材料进场需要核验什么？", TENANT, List.of(DOC_ID));

        assertNotNull(answer);
        assertFalse(Boolean.TRUE.equals(answer.getRejected()), "问题与资料相关，不应拒答");
        assertNotNull(answer.getContent());
        assertFalse(answer.getContent().isBlank(), "回答不应为空");
        assertFalse(answer.getReferences().isEmpty(), "应有引用");
        assertEquals(1, answer.getReferences().get(0).getIndex(), "引用编号从 1 开始");
        assertNotNull(answer.getReferences().get(0).getChunkId(), "引用应带 chunkId（供前端跳转）");
        assertTrue(answer.totalTokens() > 0, "应回填 token 用量");
        assertTrue(answer.getLatencyMs() > 0, "应记录耗时");
    }

    @Test
    @DisplayName("引用可回溯：引用里的 chunkId 真实存在于向量库")
    public void testAnswer_referencesResolvable() {
        uploadKnowledgeBase();

        QaAnswer answer = qaService.answer("混凝土试块怎么留置？", TENANT, List.of(DOC_ID));

        assertFalse(answer.getReferences().isEmpty());
        for (QaAnswer.Reference ref : answer.getReferences()) {
            assertNotNull(ref.getChunkId());
            assertNotNull(ref.getSnippet());
            // snippet 不应为空（说明取到了真实内容）
            assertFalse(ref.getSnippet().isBlank(), "引用摘要不应为空");
            // 分数应在合理区间
            assertTrue(ref.getScore() >= 0 && ref.getScore() <= 1.5,
                    "融合分数应在合理范围，实际 " + ref.getScore());
        }
    }

    @Test
    @DisplayName("<b>拒答</b>：与知识库完全无关的问题被拒答，且不说不知道以外的内容")
    public void testAnswer_unrelatedQuestionRejected() {
        uploadKnowledgeBase();

        // 问一个与建筑工程材料完全无关的问题
        QaAnswer answer = qaService.answer("今天北京天气怎么样？适合去爬山吗？", TENANT, List.of(DOC_ID));

        assertTrue(Boolean.TRUE.equals(answer.getRejected()), "无关问题应被拒答");
        assertNotNull(answer.getRejectReason(), "应记录拒答原因（便于统计拒答率）");
        assertTrue(answer.getReferences().isEmpty(), "拒答时不应有引用");
        assertTrue(answer.getContent().contains("无法回答") || answer.getContent().contains("没有找到"),
                "拒答话术应明确，实际：" + answer.getContent());
    }

    @Test
    @DisplayName("空知识库：任何问题都拒答（不崩溃、不幻觉）")
    public void testAnswer_emptyKnowledgeBase() {
        chunkRepository.deleteByDocId(DOC_ID, TENANT);

        QaAnswer answer = qaService.answer("材料验收标准是什么？", TENANT, List.of(DOC_ID));

        assertTrue(Boolean.TRUE.equals(answer.getRejected()), "空知识库必须拒答");
        assertTrue(answer.getReferences().isEmpty());
        assertNotNull(answer.getContent(), "拒答也要有内容（不能说空话让前端空白）");
    }

    @Test
    @DisplayName("流式输出：分片回调拼接后与完整回答一致")
    public void testAnswerStream_deltasConcatenate() {
        uploadKnowledgeBase();

        List<String> deltas = new ArrayList<>();
        List<QaService.StreamResult> results = new ArrayList<>();

        qaService.answerStream("材料进场需要核验什么？", TENANT, List.of(DOC_ID),
                deltas::add,
                results::add);

        assertFalse(deltas.isEmpty(), "流式应产生多个分片");
        assertTrue(deltas.size() > 1, "分片数应大于 1（证明是真流式而非一次性返回）");
        assertEquals(1, results.size(), "完成回调应只触发一次");

        String assembled = String.join("", deltas);
        assertFalse(assembled.isBlank(), "拼接后的文本不应为空");
        assertFalse(results.get(0).getReferences().isEmpty(), "流式完成时也应带引用");
        assertTrue(results.get(0).getPromptTokens() > 0, "应回填 token 用量");
    }

    @Test
    @DisplayName("流式拒答：无关问题同样走流式且标记 rejected")
    public void testAnswerStream_rejected() {
        uploadKnowledgeBase();

        List<String> deltas = new ArrayList<>();
        List<QaService.StreamResult> results = new ArrayList<>();

        qaService.answerStream("推荐一部好看的电影？", TENANT, List.of(DOC_ID),
                deltas::add, results::add);

        assertFalse(deltas.isEmpty(), "拒答也应走流式（前端统一处理）");
        assertEquals(1, results.size());
        assertTrue(Boolean.TRUE.equals(results.get(0).getRejected()));
        assertTrue(results.get(0).getReferences().isEmpty());
    }

    @Test
    @DisplayName("参数校验：空问题抛异常")
    public void testAnswer_emptyQuestion() {
        assertThrows(IllegalArgumentException.class, () -> qaService.answer("", TENANT, null));
        assertThrows(IllegalArgumentException.class, () -> qaService.answer(null, TENANT, null));
    }

    @Test
    @DisplayName("租户隔离：查不到其他租户的知识库")
    public void testAnswer_tenantIsolation() {
        uploadKnowledgeBase();

        // 用另一个租户问同样的问题 → 应该拒答（看不到数据）
        QaAnswer answer = qaService.answer("材料进场需要核验什么？", 2L, null);
        assertTrue(Boolean.TRUE.equals(answer.getRejected()),
                "租户 2 不应检索到租户 1 的知识库（跨租户泄漏！）");
    }

    @Test
    @DisplayName("混合检索生效：含专有名词的问题也能命中（关键词通道的贡献）")
    public void testAnswer_properNounRetrieval() {
        // 知识库里放一条带标准号的规范
        String content = "依据 GB50300-2013 建筑工程施工质量验收统一标准，"
                + "检验批质量验收合格应符合下列规定。"
                + "这是一段用于填充的其他内容说明文字。";
        vectorizeService.vectorize(DOC_ID, "验收规范.txt",
                content.getBytes(StandardCharsets.UTF_8), TENANT);

        QaAnswer answer = qaService.answer("GB50300 规定的检验批验收要求", TENANT, List.of(DOC_ID));

        assertFalse(Boolean.TRUE.equals(answer.getRejected()), "含标准号的问题应能检索到");
        assertFalse(answer.getReferences().isEmpty());
        // 检回的引用里应包含标准号
        boolean foundStandard = answer.getReferences().stream()
                .anyMatch(r -> r.getSnippet() != null && r.getSnippet().contains("GB50300"));
        assertTrue(foundStandard, "引用应包含 GB50300 所在的块");
    }

    // ============================================================ 辅助

    /**
     * 上传一份包含多主题的示例知识库文档
     */
    private void uploadKnowledgeBase() {
        String content = "第一章 材料进场验收\n\n"
                + "材料进场必须核验合格证与检验报告，并由监理单位现场抽检确认。"
                + "未经检验合格的材料不得用于工程实体，违反者由责任单位承担损失。\n\n"
                + "第二章 混凝土施工\n\n"
                + "混凝土浇筑需留置试块并送检，标准养护 28 天后进行强度检测。"
                + "试块留置数量按每 100 立方米或每工作班不少于一组执行。\n\n"
                + "第三章 安全文明施工\n\n"
                + "进入施工现场必须正确佩戴安全帽，高处作业必须系挂安全带。"
                + "施工现场禁止吸烟，临时用电必须由持证电工操作。\n\n"
                + "第四章 隐蔽工程验收\n\n"
                + "隐蔽工程在覆盖前必须经监理工程师验收签字，并留存影像资料。";
        vectorizeService.vectorize(DOC_ID, "项目管理制度.txt",
                content.getBytes(StandardCharsets.UTF_8), TENANT);
    }
}
