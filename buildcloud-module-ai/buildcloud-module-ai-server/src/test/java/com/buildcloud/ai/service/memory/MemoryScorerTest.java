package com.buildcloud.ai.service.memory;

import com.buildcloud.ai.service.chat.ChatService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆打分器单元测试（W8-P12，P3）
 *
 * <p>只测规则打分（不调 LLM、不花钱），验证「哪些该记住、哪些该忘」的判断逻辑。</p>
 *
 * @author buildcloud
 */
public class MemoryScorerTest {

    /** 不会真的被调用的 ChatService 桩（规则分在边界外时不会走 LLM） */
    private static class NoopChatService implements ChatService {
        @Override public ChatResponse chat(List<ChatMessage> messages) {
            throw new AssertionError("不该调用 LLM");
        }
        @Override public ToolChatResponse chatWithTools(List<ChatMessage> m, List<String> t) {
            throw new AssertionError("不该调用 LLM");
        }
        @Override public void streamChat(List<ChatMessage> m, DeltaConsumer d, CompleteConsumer c) {
            throw new AssertionError("不该调用 LLM");
        }
        @Override public String modelName() { return "noop"; }
    }

    private final MemoryScorer scorer = new MemoryScorer(new NoopChatService());

    @Test
    @DisplayName("用户偏好：明确说「记住」应得高分")
    public void testPreferenceHighScore() {
        int score = scorer.ruleScore("user.name", "记住，我叫张工", "preference");
        // preference=70, +20(记住), +5(user.前缀) = 95
        assertTrue(score >= 90, "明确偏好应高分，实际 " + score);
    }

    @Test
    @DisplayName("寒暄类：应得低分，不占记忆")
    public void testChitchatLowScore() {
        int score = scorer.ruleScore("temp.topic", "今天天气不错", "conclusion");
        // conclusion=45, -20(今天) = 25
        assertTrue(score < 35, "寒暄应低分，实际 " + score);
    }

    @Test
    @DisplayName("关键数据：含数字应加分")
    public void testNumericBoost() {
        int without = scorer.ruleScore("proj.stock", "库存充足", "fact");
        int with = scorer.ruleScore("proj.stock", "库存还有 1997021 件", "fact");
        assertTrue(with > without, "含数字应更高分，" + without + " vs " + with);
    }

    @Test
    @DisplayName("一次性信息：含时态词应减分")
    public void testTemporalPenalty() {
        int stable = scorer.ruleScore("proj.info", "项目A的负责人是李四", "fact");
        int temporary = scorer.ruleScore("proj.info", "刚才项目A的负责人说了句", "fact");
        assertTrue(temporary < stable, "临时信息应更低分，" + stable + " vs " + temporary);
    }

    @Test
    @DisplayName("过短内容：信息量不足应减分")
    public void testTooShortPenalty() {
        int score = scorer.ruleScore("x.y", "好", "fact");
        // fact=60, -15(太短) = 45
        assertTrue(score <= 50, "过短应减分，实际 " + score);
    }

    @Test
    @DisplayName("分数边界：永不超 0~100")
    public void testScoreBounds() {
        int max = scorer.ruleScore("user.pref", "记住我喜欢默认用1号库 123", "preference");
        int min = scorer.ruleScore("t", "今天刚才临时随便", "conclusion");
        assertTrue(max <= 100, "上限 100，实际 " + max);
        assertTrue(min >= 0, "下限 0，实际 " + min);
    }

    @Test
    @DisplayName("规则分在边界外时不调 LLM（省钱）")
    public void testNoLlmCallOutsideBorder() {
        // 明确高重要：规则分 > 75，不该调 LLM
        MemoryScorer.ScoreResult high = scorer.score("user.name", "记住我叫张工", "preference");
        assertNull(high.llmScore, "规则分高时不该调 LLM");
        assertTrue(high.importance >= 75);

        // 明显低重要：规则分 < 35，不该调 LLM
        MemoryScorer.ScoreResult low = scorer.score("temp", "今天天气不错", "conclusion");
        assertNull(low.llmScore, "规则分低时不该调 LLM");
        assertTrue(low.importance < 35);
    }

    @Test
    @DisplayName("打分结果带可解释的依据")
    public void testReasonPresent() {
        MemoryScorer.ScoreResult r = scorer.score("user.name", "记住我叫张工", "preference");
        assertNotNull(r.reason);
        assertFalse(r.reason.isBlank(), "应说明打分依据");
    }
}
