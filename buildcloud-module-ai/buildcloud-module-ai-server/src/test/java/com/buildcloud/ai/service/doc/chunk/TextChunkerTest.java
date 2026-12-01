package com.buildcloud.ai.service.doc.chunk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分块器单测（W7-P2）
 *
 * <p>分块是 RAG 里最影响效果的一环，也是最容易被「看起来能跑」掩盖问题的一环——
 * 块切烂了检索仍然「有结果」，但答不对。所以这里重点测**边界与结构保持**。</p>
 *
 * @author buildcloud
 */
public class TextChunkerTest {

    @Test
    @DisplayName("基础切分：超长文本被切成多块，每块不超过 size")
    public void testSplit_basic() {
        // 造 30 个句子，每句约 20 字 → 总长约 600，size=100 应切成 6 块以上
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append("这是第").append(i).append("条材料验收规范要求内容说明。");
        }
        TextChunker chunker = new TextChunker(100, 20, 10);
        List<TextChunker.Chunk> chunks = chunker.split(sb.toString());

        assertTrue(chunks.size() > 3, "应切成多块，实际 " + chunks.size());
        for (TextChunker.Chunk chunk : chunks) {
            assertTrue(chunk.getContent().length() <= 100,
                    "块 " + chunk.getIndex() + " 长度 " + chunk.getContent().length() + " 超过 size=100");
        }
        // 序号连续
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).getIndex(), "块序号应按顺序连续");
        }
    }

    @Test
    @DisplayName("短文本：不超过 size 时只产生一块（不无谓切分）")
    public void testSplit_shortTextSingleChunk() {
        TextChunker chunker = new TextChunker(512, 64, 10);
        List<TextChunker.Chunk> chunks = chunker.split("这是一段很短的文本，用于验证短内容不会被切碎。");
        assertEquals(1, chunks.size(), "短文本应只切出一块");
        assertTrue(chunks.get(0).getContent().contains("短内容"));
    }

    @Test
    @DisplayName("重叠生效：相邻块有公共片段（保证跨块语义连续）")
    public void testSplit_overlapExists() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            sb.append("材料进场必须核验合格证与检验报告，编号").append(i).append("。");
        }
        TextChunker chunker = new TextChunker(80, 30, 10);
        List<TextChunker.Chunk> chunks = chunker.split(sb.toString());
        assertTrue(chunks.size() >= 2, "应至少切出两块");

        // 检查相邻两块存在重叠：前一块的尾部应出现在后一块的开头附近
        boolean foundOverlap = false;
        for (int i = 0; i < chunks.size() - 1; i++) {
            String cur = chunks.get(i).getContent();
            String next = chunks.get(i + 1).getContent();
            // 取前一块尾部 15 个字符，看是否出现在后一块中
            if (cur.length() >= 15) {
                String tail = cur.substring(cur.length() - 15);
                if (next.contains(tail)) {
                    foundOverlap = true;
                    break;
                }
            }
        }
        assertTrue(foundOverlap, "相邻块之间应有重叠内容（overlap=30 未生效）");
    }

    @Test
    @DisplayName("过短块被丢弃：小于 minLength 的尾块不入库")
    public void testSplit_minLengthFiltered() {
        // 主内容 100 字 + 一个 5 字的尾巴
        String text = "这是一段长度足够的正文内容用于测试最小块长度过滤机制是否正常工作。".repeat(3) + "尾巴";
        TextChunker chunker = new TextChunker(200, 20, 50);
        List<TextChunker.Chunk> chunks = chunker.split(text);
        for (TextChunker.Chunk chunk : chunks) {
            assertTrue(chunk.getContent().length() >= 50,
                    "长度 " + chunk.getContent().length() + " 的块低于 minLength=50，应被丢弃");
        }
    }

    @Test
    @DisplayName("空文本：返回空列表而不是抛异常")
    public void testSplit_emptyText() {
        TextChunker chunker = new TextChunker(100, 20, 10);
        assertTrue(chunker.split(null).isEmpty());
        assertTrue(chunker.split("").isEmpty());
        assertTrue(chunker.split("   ").isEmpty());
    }

    @Test
    @DisplayName("单句超长：无标点的长文本被硬切（不撑爆 size）")
    public void testSplit_singleOversizedSentence() {
        // 一个没有标点的长串（模拟表格/代码块）
        String longSentence = "A".repeat(500);
        TextChunker chunker = new TextChunker(100, 0, 10);
        List<TextChunker.Chunk> chunks = chunker.split(longSentence);
        assertTrue(chunks.size() >= 5, "500 字无标点文本应被硬切成至少 5 块，实际 " + chunks.size());
        for (TextChunker.Chunk chunk : chunks) {
            assertTrue(chunk.getContent().length() <= 100,
                    "硬切后每块不能超过 size，实际 " + chunk.getContent().length());
        }
    }

    @Test
    @DisplayName("参数校验：非法 size/overlap 立即报错（不静默）")
    public void testConstructor_invalidParams() {
        assertThrows(IllegalArgumentException.class, () -> new TextChunker(0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new TextChunker(100, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> new TextChunker(100, 150, 0));
        // 边界：overlap = size - 1 合法
        assertDoesNotThrow(() -> new TextChunker(100, 99, 0));
    }

    @Test
    @DisplayName("内容完整性：所有块拼起来应覆盖原文（不丢内容）")
    public void testSplit_contentCoverage() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append("第六章 材料验收规则第").append(i).append("条。");
        }
        String original = sb.toString();
        TextChunker chunker = new TextChunker(60, 10, 5);
        List<TextChunker.Chunk> chunks = chunker.split(original);

        // 用「所有块合起来的字符集合"覆盖"原文」来判断：允许重叠导致的重复
        StringBuilder all = new StringBuilder();
        chunks.forEach(c -> all.append(c.getContent()));
        // 原文里每个 3 字片段都应能在拼接结果中找到
        int missing = 0;
        for (int i = 0; i + 3 <= original.length(); i += 3) {
            String piece = original.substring(i, i + 3);
            if (!all.toString().contains(piece)) {
                missing++;
            }
        }
        assertEquals(0, missing, "有 " + missing + " 个三字片段在分块结果中丢失");
    }
}
