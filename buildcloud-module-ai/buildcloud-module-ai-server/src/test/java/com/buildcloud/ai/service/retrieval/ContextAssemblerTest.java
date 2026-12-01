package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.framework.config.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 上下文组装器单测（W7-P3）
 *
 * <p>重点验证三件事：编号与顺序一致、token 预算裁剪、拒答提示词正确。
 * 这三点决定了「引用溯源」能不能对上号、以及成本会不会失控。</p>
 *
 * @author buildcloud
 */
public class ContextAssemblerTest {

    private ContextAssembler assembler;
    private AiProperties props;

    @BeforeEach
    public void setUp() {
        props = new AiProperties();
        assembler = new ContextAssembler(props);
    }

    @Test
    @DisplayName("基础组装：每段资料带 [1][2] 编号，顺序与传入一致")
    public void testAssemble_numbering() {
        List<HybridRetriever.FusedHit> hits = List.of(
                hit(1L, "材料进场必须核验合格证与检验报告。"),
                hit(2L, "混凝土浇筑需留置试块并送检。"),
                hit(3L, "安全帽必须正确佩戴。"));

        ContextAssembler.AssembledPrompt prompt = assembler.assemble("材料进场要验什么？", hits);

        assertTrue(prompt.getSystemPrompt().contains("[1] 材料进场必须核验合格证与检验报告。"));
        assertTrue(prompt.getSystemPrompt().contains("[2] 混凝土浇筑需留置试块并送检。"));
        assertTrue(prompt.getSystemPrompt().contains("[3] 安全帽必须正确佩戴。"));
        assertEquals(3, prompt.getUsedHits().size());
        assertEquals(1L, prompt.getUsedHits().get(0).getChunkId(), "第 1 个引用应是最先传入的块");
    }

    @Test
    @DisplayName("提示词含引用标注要求（否则模型不会标注来源，溯源就失效）")
    public void testAssemble_requiresCitation() {
        ContextAssembler.AssembledPrompt prompt =
                assembler.assemble("问题", List.of(hit(1L, "资料内容足够长的一段话用于测试。")));
        assertTrue(prompt.getSystemPrompt().contains("标注依据的资料编号"),
                "提示词必须要求模型标注引用编号");
        assertTrue(prompt.getSystemPrompt().contains("不要编造"),
                "提示词必须禁止编造");
    }

    @Test
    @DisplayName("token 预算：超长上下文被裁剪，且优先保留高分块")
    public void testAssemble_budgetTrim() {
        // 造 20 个块，每块约 500 字 → 总计约 1 万字 ≈ 12000 token，超过 6000 预算
        List<HybridRetriever.FusedHit> hits = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            hits.add(hit((long) (i + 1), "这是第" + i + "段资料内容，".repeat(50)));
        }

        ContextAssembler.AssembledPrompt prompt = assembler.assemble("问题", hits);

        assertTrue(prompt.getUsedHits().size() < 20,
                "超预算时不应把所有块都塞进去，实际用了 " + prompt.getUsedHits().size());
        assertTrue(prompt.getUsedHits().size() >= 1, "至少保留一块");
        assertTrue(prompt.getDroppedByBudget() > 0, "应有块被预算裁剪掉");
        // 保留的必须是前面的（高分）块
        assertEquals(1L, prompt.getUsedHits().get(0).getChunkId(), "应保留第一个（最高分）块");
        assertTrue(prompt.getEstimatedTokens() <= 6000 + 2000,
                "估算 token 不应远超预算，实际 " + prompt.getEstimatedTokens());
    }

    @Test
    @DisplayName("拒答提示词：明确告知无资料，且禁止使用通用知识")
    public void testAssembleReject() {
        ContextAssembler.AssembledPrompt prompt =
                assembler.assembleReject("无关问题", "检索相关度不足");

        assertTrue(prompt.getSystemPrompt().contains("没有找到相关资料")
                        || prompt.getSystemPrompt().contains("检索相关度不足"),
                "拒答提示词应说明原因");
        assertTrue(prompt.getSystemPrompt().contains("不要编造")
                        || prompt.getSystemPrompt().contains("**不要**用你的通用知识"),
                "拒答提示词必须禁止编造");
        assertTrue(prompt.getUsedHits().isEmpty(), "拒答时不应有引用");
    }

    @Test
    @DisplayName("空内容块被跳过（不产生空编号）")
    public void testAssemble_skipEmptyChunks() {
        List<HybridRetriever.FusedHit> hits = List.of(
                hit(1L, "第一段有效内容足够长用于测试。"),
                hit(2L, "   "),
                hit(3L, "第三段有效内容足够长用于测试。"));

        ContextAssembler.AssembledPrompt prompt = assembler.assemble("问题", hits);

        assertEquals(2, prompt.getUsedHits().size(), "空块应被跳过");
        assertTrue(prompt.getSystemPrompt().contains("[2] 第三段"),
                "编号应连续（空块不占编号），实际提示词：" + prompt.getSystemPrompt());
    }

    @Test
    @DisplayName("单块超长：即使只有一块也要塞进去（不能因为预算而完全没上下文）")
    public void testAssemble_singleOversizedChunk() {
        String huge = "超长内容".repeat(2000);  // 约 8000 字 ≈ 9600 token，超预算
        ContextAssembler.AssembledPrompt prompt =
                assembler.assemble("问题", List.of(hit(1L, huge)));
        assertEquals(1, prompt.getUsedHits().size(),
                "只有一块时即使超预算也应保留（否则完全没有依据）");
    }

    private HybridRetriever.FusedHit hit(Long chunkId, String content) {
        HybridRetriever.FusedHit hit = new HybridRetriever.FusedHit();
        hit.setChunkId(chunkId);
        hit.setDocId(100L);
        hit.setChunkIndex(chunkId.intValue());
        hit.setContent(content);
        hit.setFinalScore(0.9);
        hit.setVectorScore(0.8);
        hit.setKeywordScore(0.1);
        hit.setNeighborExpanded(false);
        return hit;
    }
}
