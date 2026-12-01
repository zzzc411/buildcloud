package com.buildcloud.ai.service.doc.chunk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 结构化分块器单测（W8，plan-sp-rag-optimization P2）
 *
 * <p>重点验证四件事：标题识别、父子关系、上下文注入、不切穿句子。
 * 这些是"分块质量"的基础，先在这里锁死，再去跑真实评测对比。</p>
 *
 * @author buildcloud
 */
public class StructuredChunkerTest {

    @Test
    @DisplayName("标题识别：中文章节条 + Markdown + 阿拉伯数字都能识别")
    public void testHeadingDetection() {
        String text = """
                # 第一章 总则

                为规范管理，制定本制度。

                ## 第 1.1 条 目的

                本条说明目的。

                ## 第 1.2 条 范围

                本条说明范围。

                ### 1.2.1 细则

                细则内容在这里，长度需要超过最小值。
                """;
        StructuredChunker chunker = new StructuredChunker(200, 600, 5, false);
        var result = chunker.split(text);

        assertTrue(result.isHeadingDetected(), "应识别到标题层级");
        assertTrue(result.getSectionCount() >= 3,
                "应切出至少 3 个小节，实际 " + result.getSectionCount());
        assertFalse(result.getChildren().isEmpty(), "应产生子块");
    }

    @Test
    @DisplayName("章节路径：子块携带正确的 sectionPath")
    public void testSectionPath() {
        String text = """
                # 第三章 混凝土施工规范

                ## 第 3.2 条 混凝土养护

                混凝土浇筑完成后应在 12 小时内开始养护，养护时间不少于 7 天。
                """;
        StructuredChunker chunker = new StructuredChunker(300, 900, 5, false);
        var result = chunker.split(text);

        assertFalse(result.getChildren().isEmpty());
        // 【修正】不能取 get(0)——第一个小节可能只有标题行（没有正文），
        // 它的 path 自然只有章没有条。要取**包含正文**的那个子块来验证，
        // 因为"路径是否完整"只有在有实质内容的块上才有意义（W8 实测踩到）。
        var target = result.getChildren().stream()
                .filter(c -> c.getContent().contains("养护"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到包含「养护」正文的子块，实际路径："
                        + result.getChildren().stream().map(StructuredChunker.Chunk::getSectionPath).toList()));
        String path = target.getSectionPath();
        assertTrue(path.contains("第三章") || path.contains("混凝土"),
                "章节路径应包含章节名，实际：" + path);
        assertTrue(path.contains("第 3.2 条") || path.contains("养护"),
                "章节路径应包含小节名，实际：" + path);
    }

    @Test
    @DisplayName("<b>上下文注入</b>：child 内容前缀带【章节路径】")
    public void testSectionPathInjection() {
        String text = """
                # 第三章 混凝土施工规范

                ## 第 3.2 条 混凝土养护

                混凝土浇筑完成后应在 12 小时内开始养护。
                """;
        StructuredChunker chunker = new StructuredChunker(300, 900, 5, true);
        var result = chunker.split(text);

        assertFalse(result.getChildren().isEmpty());
        // 同样要取包含正文的块（见 testSectionPath 的说明）
        String childContent = result.getChildren().stream()
                .filter(c -> c.getContent().contains("12"))
                .findFirst()
                .map(StructuredChunker.Chunk::getContent)
                .orElseThrow(() -> new AssertionError("未找到包含「12」的子块"));
        assertTrue(childContent.startsWith("【"),
                "开启注入时内容应以【开头，实际：" + childContent);
        assertTrue(childContent.contains("】"),
                "注入内容应有闭合括号，实际：" + childContent);
        assertTrue(childContent.contains("12"),
                "注入后仍应包含原文关键内容");
    }

    @Test
    @DisplayName("父子关系：每个 child 都有 parentId，且 parent 存在")
    public void testParentChildLink() {
        String text = """
                # 第一章 材料管理

                ## 第 1.1 条 进场验收

                材料进场必须核验合格证。未经检验的材料不得使用。
                验收记录应归档保存。

                ## 第 1.2 条 存储要求

                材料应分类堆放。水泥应防潮存放。
                """;
        StructuredChunker chunker = new StructuredChunker(50, 300, 5, false);
        var result = chunker.split(text);

        assertFalse(result.getChildren().isEmpty(), "应产生子块");
        java.util.Set<Long> parentIds = new java.util.HashSet<>();
        result.getParents().forEach(p -> parentIds.add(p.getId()));

        for (var child : result.getChildren()) {
            assertNotNull(child.getParentId(), "每个子块都应有 parentId");
            assertTrue(parentIds.contains(child.getParentId()),
                    "子块的 parentId 必须指向真实存在的父块");
            assertEquals(StructuredChunker.Chunk.ROLE_CHILD, child.getRole());
        }
        for (var parent : result.getParents()) {
            assertEquals(StructuredChunker.Chunk.ROLE_PARENT, parent.getRole());
            assertNull(parent.getParentId(), "父块自身无父块");
        }
    }

    @Test
    @DisplayName("不切穿句子：每个 child 都以标点或内容自然结尾")
    public void testNoSentenceCut() {
        StringBuilder sb = new StringBuilder();
        sb.append("# 第一章 测试\n\n");
        for (int i = 0; i < 20; i++) {
            sb.append("第").append(i).append("句话说明了一个完整的规则要求内容。");
        }
        StructuredChunker chunker = new StructuredChunker(80, 900, 5, false);
        var result = chunker.split(sb.toString());

        assertTrue(result.getChildren().size() > 2, "应切出多块");
        for (var child : result.getChildren()) {
            String c = child.getContent().trim();
            // 子块应以句号结尾（或是因为整节刚好在此结束）
            assertTrue(c.endsWith("。") || c.endsWith("章") || c.endsWith("测试"),
                    "子块不应在句子中间被切断，实际结尾：" + c.substring(Math.max(0, c.length() - 10)));
        }
    }

    @Test
    @DisplayName("无标题文档：降级为整篇一节（不丢内容）")
    public void testNoHeadingFallback() {
        String text = "这是一段没有任何标题的纯文本内容，用于验证降级逻辑。" +
                "它应该被当作一个整体小节处理，而不是报错或丢内容。";
        StructuredChunker chunker = new StructuredChunker(500, 1000, 5, false);
        var result = chunker.split(text);

        assertFalse(result.isHeadingDetected(), "无标题时应标记未识别到标题");
        assertEquals(1, result.getSectionCount(), "应降级为 1 个小节");
        assertFalse(result.getChildren().isEmpty(), "仍应产出子块");
        assertTrue(result.getChildren().get(0).getContent().contains("降级逻辑"),
                "内容不能丢");
    }

    @Test
    @DisplayName("空输入：返回空结果而不抛异常")
    public void testEmptyInput() {
        StructuredChunker chunker = new StructuredChunker(200, 600, 5, false);
        assertTrue(chunker.split(null).getChildren().isEmpty());
        assertTrue(chunker.split("").getChildren().isEmpty());
        assertTrue(chunker.split("   \n  ").getChildren().isEmpty());
    }

    @Test
    @DisplayName("参数校验：非法参数立即报错")
    public void testInvalidParams() {
        assertThrows(IllegalArgumentException.class,
                () -> new StructuredChunker(0, 100, 5, false));
        assertThrows(IllegalArgumentException.class,
                () -> new StructuredChunker(200, 100, 5, false));   // parent < child
    }

    @Test
    @DisplayName("真实文档规模：12000 字制度文档能切出合理数量的块")
    public void testRealisticScale() {
        // 用 V2 知识库做真实规模测试（不调 LLM）
        String content = com.buildcloud.ai.service.eval.EvalKnowledgeBaseV2.content();
        StructuredChunker chunker = new StructuredChunker(200, 1200, 30, true);
        var result = chunker.split(content);

        System.out.printf("[结构化分块] 原文 %d 字 → %s%n", content.length(), result.summary());
        System.out.printf("  parent 平均 %.0f 字, child 平均 %.0f 字%n",
                result.getParents().stream().mapToInt(p -> p.getContent().length()).average().orElse(0),
                result.getChildren().stream().mapToInt(c -> c.getContent().length()).average().orElse(0));

        assertTrue(result.isHeadingDetected(), "V2 知识库有明确章节，应识别到标题");
        assertTrue(result.getSectionCount() >= 10,
                "应有至少 10 个小节，实际 " + result.getSectionCount());
        assertTrue(result.getChildren().size() >= 15,
                "应有至少 15 个子块，实际 " + result.getChildren().size());

        // 子块不应过大
        for (var child : result.getChildren()) {
            assertTrue(child.getContent().length() <= 200 + 200,
                    "子块长度应在合理范围（含注入路径），实际 " + child.getContent().length());
        }
    }
}
