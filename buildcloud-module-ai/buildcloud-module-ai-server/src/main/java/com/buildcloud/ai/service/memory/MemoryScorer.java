package com.buildcloud.ai.service.memory;

import com.buildcloud.ai.service.chat.ChatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 记忆重要性打分器（W8-P12，P3）
 *
 * <h3>为什么是「规则 + LLM」双通道</h3>
 * <table border="1">
 *   <tr><th>通道</th><th>成本</th><th>擅长</th><th>用在哪</th></tr>
 *   <tr><td>规则</td><td>0</td><td>明确信号（"记住…"、工具返回的数字）</td><td>全部记忆先过一遍</td></tr>
 *   <tr><td>LLM</td><td>~50 token/次</td><td>判断语义重要性（模糊的偏好表达）</td><td>只对**规则分落在边界区间**的样本</td></tr>
 * </table>
 *
 * <p><b>为什么不全用 LLM</b>：每条记忆都调一次模型，成本随对话量线性上涨，
 * 而大部分记忆的重要性规则就能判断（"我姓张"显然该记，"今天天气不错"显然不该记）。
 * 只有规则分落在 [BORDER_LOW, BORDER_HIGH] 这种「拿不准」的区间时才花钱调模型。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class MemoryScorer {

    /** 规则分低于此值：显然不重要，直接定低分，不调 LLM */
    private static final int BORDER_LOW = 35;
    /** 规则分高于此值：显然重要，直接定高分，不调 LLM */
    private static final int BORDER_HIGH = 75;
    /** 中性分（无信号时的起点） */
    private static final int NEUTRAL = 50;

    private final ChatService chatService;

    public MemoryScorer(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 打分结果
     */
    public static class ScoreResult {
        /** 最终重要性（0~100） */
        public int importance;
        /** 规则分 */
        public int ruleScore;
        /** LLM 分（未调用时为 null） */
        public Integer llmScore;
        /** 依据说明（便于排查「为什么这条被记住了」） */
        public String reason;
    }

    /**
     * 给一条记忆打分
     *
     * @param memoryKey   记忆键（如 user.name）
     * @param memoryValue 记忆内容
     * @param memoryType  类型：fact / preference / conclusion
     * @return 打分结果
     */
    public ScoreResult score(String memoryKey, String memoryValue, String memoryType) {
        ScoreResult r = new ScoreResult();
        r.ruleScore = ruleScore(memoryKey, memoryValue, memoryType);

        // 规则分在边界之外 → 直接采信，不花钱
        if (r.ruleScore < BORDER_LOW) {
            r.importance = r.ruleScore;
            r.reason = "规则判定：低重要信号（如寒暄/临时话题）";
            return r;
        }
        if (r.ruleScore > BORDER_HIGH) {
            r.importance = r.ruleScore;
            r.reason = "规则判定：高重要信号（明确偏好/关键数据）";
            return r;
        }

        // 边界区间 → 调 LLM 精细判断
        Integer llm = llmScore(memoryKey, memoryValue, memoryType);
        r.llmScore = llm;
        if (llm == null) {
            // LLM 不可用：退回规则分（不能因为打分失败就丢记忆）
            r.importance = r.ruleScore;
            r.reason = "LLM 不可用，退回规则分";
            return r;
        }
        // 规则 40% + LLM 60%：LLM 语义判断更准，但保留规则分兜底规则性信号
        r.importance = (int) Math.round(r.ruleScore * 0.4 + llm * 0.6);
        r.reason = String.format("规则%d×0.4 + LLM%d×0.6", r.ruleScore, llm);
        return r;
    }

    /**
     * 规则打分
     *
     * <p>权重设计（全部基于可解释的信号，不做黑箱）：</p>
     * <ul>
     *   <li>类型 preference（用户偏好）→ 基础 70；fact → 60；conclusion → 45</li>
     *   <li>含「记住/以后都/我喜欢/我习惯/默认」→ +20（明确要求记住）</li>
     *   <li>含数字/金额/编号 → +15（数据类记忆更容易过期误导，但也更重要）</li>
     *   <li>含「今天/刚才/临时」等时态词 → -20（一次性信息，不该长期记）</li>
     *   <li>内容过短（&lt;4 字）→ -15（信息量不足）</li>
     * </ul>
     */
    int ruleScore(String memoryKey, String memoryValue, String memoryType) {
        int score = switch (memoryType == null ? "fact" : memoryType) {
            case "preference" -> 70;
            case "fact" -> 60;
            case "conclusion" -> 45;
            default -> NEUTRAL;
        };

        String v = memoryValue == null ? "" : memoryValue;
        String k = memoryKey == null ? "" : memoryKey;

        // 明确要求记住
        if (containsAny(v, "记住", "以后都", "我喜欢", "我习惯", "默认", "别再", "下次", "一律")) {
            score += 20;
        }
        // 数据类
        if (v.matches(".*\\d.*")) {
            score += 15;
        }
        // 一次性时态词
        if (containsAny(v, "今天", "刚才", "临时", "这一次", "随便")) {
            score -= 20;
        }
        // 信息量不足
        if (v.length() < 4) {
            score -= 15;
        }
        // 键名带 user. / pref. 前缀是稳定偏好
        if (k.startsWith("user.") || k.startsWith("pref.")) {
            score += 5;
        }

        // 夹到 0~100
        return Math.max(0, Math.min(100, score));
    }

    /**
     * LLM 打分（只对边界样本调用）
     *
     * @return 0~100；调用失败返回 null（调用方退回规则分）
     */
    private Integer llmScore(String memoryKey, String memoryValue, String memoryType) {
        try {
            String prompt = "判断下面这条「对话记忆」对长期辅助用户的importance（0-100）。\n"
                    + "打分标准：\n"
                    + "- 80-100：用户长期偏好、关键身份信息、反复出现的约束\n"
                    + "- 50-79：项目相关的稳定事实\n"
                    + "- 20-49：一次性信息、短期上下文\n"
                    + "- 0-19：寒暄、无关内容\n"
                    + "只输出一个整数，不要任何解释。\n\n"
                    + "类型：" + memoryType + "\n"
                    + "键：" + memoryKey + "\n"
                    + "内容：" + memoryValue;

            ChatService.ChatResponse resp = chatService.chat(java.util.List.of(
                    ChatService.ChatMessage.system("你是记忆重要性评分器，只输出整数。"),
                    ChatService.ChatMessage.user(prompt)));

            String content = resp.getContent() == null ? "" : resp.getContent().trim();
            // 从可能带解释的输出里提取第一个整数
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d{1,3}").matcher(content);
            if (m.find()) {
                int v = Integer.parseInt(m.group());
                return Math.max(0, Math.min(100, v));
            }
            log.warn("[llmScore][无法解析打分输出: {}]", abbreviate(content));
            return null;
        } catch (Exception e) {
            log.warn("[llmScore][调用失败，退回规则分]", e);
            return null;
        }
    }

    private static boolean containsAny(String s, String... words) {
        for (String w : words) {
            if (s.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 30 ? s : s.substring(0, 30) + "...");
    }
}
