package com.buildcloud.ai.service.memory;

import com.buildcloud.ai.service.chat.ChatService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 上下文压缩器单元测试（W8-P12，P4）
 *
 * <p>验证三级降级策略：L0 不压 / L1 LLM 摘要 / L2 硬裁剪。</p>
 *
 * @author buildcloud
 */
public class ContextCompressorTest {

    /** 可控的 ChatService 桩：返回固定摘要或抛异常 */
    private static class StubChatService implements ChatService {
        private final String summary;
        private final boolean fail;

        StubChatService(String summary, boolean fail) {
            this.summary = summary;
            this.fail = fail;
        }

        @Override public ChatResponse chat(List<ChatMessage> messages) {
            if (fail) {
                throw new IllegalStateException("LLM 不可用");
            }
            ChatResponse r = new ChatResponse();
            r.setContent(summary);
            r.setPromptTokens(10);
            r.setCompletionTokens(20);
            return r;
        }
        @Override public ToolChatResponse chatWithTools(List<ChatMessage> m, List<String> t) {
            throw new UnsupportedOperationException();
        }
        @Override public void streamChat(List<ChatMessage> m, DeltaConsumer d, CompleteConsumer c) {
            throw new UnsupportedOperationException();
        }
        @Override public String modelName() { return "stub"; }
    }

    /** 造一段对话：system + N 轮问答 */
    private List<ChatService.ChatMessage> buildDialog(int turns, int charsPerMsg) {
        List<ChatService.ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatService.ChatMessage.system("你是助手"));
        String filler = "x".repeat(charsPerMsg);
        for (int i = 0; i < turns; i++) {
            msgs.add(ChatService.ChatMessage.user("问题" + i + filler));
            msgs.add(ChatService.ChatMessage.assistant("回答" + i + filler));
        }
        return msgs;
    }

    @Test
    @DisplayName("L0：token 未超阈值时不压缩")
    public void testNoCompressBelowThreshold() {
        ContextCompressor c = new ContextCompressor(new StubChatService("摘要", false));
        List<ChatService.ChatMessage> msgs = buildDialog(2, 50);   // 很短

        ContextCompressor.CompressResult r = c.compress(msgs);

        assertFalse(r.compressed, "短对话不该压缩");
        assertEquals("none", r.level);
        assertEquals(r.beforeTokens, r.afterTokens);
    }

    @Test
    @DisplayName("L1：超阈值时用 LLM 摘要，消息数减少")
    public void testLlmSummary() {
        ContextCompressor c = new ContextCompressor(new StubChatService("用户询问了库存和项目情况", false));
        // 造长对话：40 轮 × 每条 400 字 ≈ 40*2*400*1.2 = 38400 token > 21000 阈值
        List<ChatService.ChatMessage> msgs = buildDialog(40, 400);
        int before = c.estimateTokens(msgs);
        assertTrue(before > 21000, "测试前提：应超阈值，实际 " + before);

        ContextCompressor.CompressResult r = c.compress(msgs);

        assertTrue(r.compressed, "应触发压缩");
        assertTrue(r.level.startsWith("llm-summary"), "应走 LLM 摘要，实际 " + r.level);
        assertTrue(r.afterTokens < r.beforeTokens, "压缩后应更小");
        assertNotNull(r.summary, "应有摘要");
        // 摘要 + 保留最近 3 轮：消息数应大幅减少
        assertTrue(r.messages.size() < msgs.size(), "消息数应减少");
    }

    @Test
    @DisplayName("L2：LLM 失败时降级为硬裁剪")
    public void testHardTrimFallback() {
        ContextCompressor c = new ContextCompressor(new StubChatService(null, true));
        List<ChatService.ChatMessage> msgs = buildDialog(40, 400);

        ContextCompressor.CompressResult r = c.compress(msgs);

        assertTrue(r.compressed, "应触发压缩");
        assertTrue(r.level.contains("hard-trim"), "应降级为硬裁剪，实际 " + r.level);
        assertTrue(r.afterTokens < r.beforeTokens, "裁剪后应更小");
    }

    @Test
    @DisplayName("硬裁剪保留 system 与最后一条（当前问题）")
    public void testTrimKeepsSystemAndLast() {
        ContextCompressor c = new ContextCompressor(new StubChatService(null, true));
        List<ChatService.ChatMessage> msgs = buildDialog(40, 400);
        String lastContent = msgs.get(msgs.size() - 1).getContent();

        ContextCompressor.CompressResult r = c.compress(msgs);

        // 第一条应是 system
        assertEquals("system", r.messages.get(0).getRole(), "必须保留 system");
        // 最后一条应是原最后一条
        assertEquals(lastContent, r.messages.get(r.messages.size() - 1).getContent(),
                "必须保留当前问题/最新消息");
    }

    @Test
    @DisplayName("L3：单条消息超大时截断内容并标注")
    public void testTruncateOversizedMessage() {
        ContextCompressor c = new ContextCompressor(new StubChatService(null, true));
        List<ChatService.ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatService.ChatMessage.system("你是助手"));
        // 单条 10 万字：硬裁剪删不掉（只有 system + 1 条），必须靠 L3 截断
        msgs.add(ChatService.ChatMessage.user("x".repeat(100000)));

        ContextCompressor.CompressResult r = c.compress(msgs);

        assertTrue(r.compressed, "应触发压缩");
        assertTrue(r.level.contains("truncate"), "应走到 L3 截断，实际 " + r.level);
        assertTrue(r.afterTokens < r.beforeTokens, "截断后应更小");

        // 截断标记应存在，让模型知道信息不完整
        String lastContent = r.messages.get(r.messages.size() - 1).getContent();
        assertTrue(lastContent.contains("已截断"), "应标注截断提示");
        assertTrue(lastContent.length() < 100000, "内容应被截短");
    }

    @Test
    @DisplayName("估算 token：中文按 1.2 倍，含消息开销")
    public void testEstimateTokens() {
        ContextCompressor c = new ContextCompressor(new StubChatService("", false));
        List<ChatService.ChatMessage> msgs = List.of(
                ChatService.ChatMessage.user("1234567890"));   // 10 字
        // 10 * 1.2 = 12, + 4 开销 = 16
        assertEquals(16, c.estimateTokens(msgs));
    }

    @Test
    @DisplayName("历史太短无法摘要时直接走硬裁剪")
    public void testTooShortToSummarize() {
        // 只有 system + 1 轮，无法摘要（splitAt<=1）
        ContextCompressor c = new ContextCompressor(new StubChatService("摘要", false));
        List<ChatService.ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatService.ChatMessage.system("你是助手"));
        // 塞一条超长消息让 token 超阈值，但历史轮数不够摘要
        msgs.add(ChatService.ChatMessage.user("问题" + "x".repeat(30000)));

        ContextCompressor.CompressResult r = c.compress(msgs);

        // 只提交了 system + 1 条，splitAt = 0 <= 1 → 不能摘要，走 L2
        assertTrue(r.level.contains("hard-trim") || !r.compressed,
                "应硬裁剪或不动，实际 " + r.level);
    }
}
