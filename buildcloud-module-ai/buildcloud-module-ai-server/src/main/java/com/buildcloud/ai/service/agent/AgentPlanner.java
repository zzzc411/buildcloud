package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.service.chat.ChatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 任务规划器（W8-P16，P3）
 *
 * <h3>解决什么问题</h3>
 * <p>简单问题（「库存多少」）直接调工具即可；但复杂问题（「对比项目 A 和 B 的库存，哪个需要补货？」）
 * 需要先想清楚**先查什么、再查什么**。不规划的话，模型容易漏查或顺序错乱。</p>
 *
 * <h3>规划 vs 不规划的取舍</h3>
 * <table border="1">
 *   <tr><th></th><th>规划</th><th>不规划</th></tr>
 *   <tr><td>额外成本</td><td>+500ms、+200 token</td><td>0</td></tr>
 *   <tr><td>复杂问题成功率</td><td>更高（有明确步骤）</td><td>容易漏查</td></tr>
 *   <tr><td>简单问题</td><td><b>纯浪费</b></td><td>正好</td></tr>
 * </table>
 *
 * <p><b>所以关键在「判断要不要规划」</b>，而不是无脑每次都规划。这里用两段式：</p>
 * <ol>
 *   <li><b>规则预判</b>（零成本）：明显简单的问题直接跳过；</li>
 *   <li><b>LLM 判断</b>（只在规则拿不准时）：让模型判断复杂度并生成计划。</li>
 * </ol>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class AgentPlanner {

    /** 计划最大步数 */
    private static final int MAX_STEPS = 5;

    /** 明显简单的问题特征：短句、单一意图、无并列/对比/多条件 */
    private static final Pattern SIMPLE_PATTERN =
            Pattern.compile("^(你好|hi|hello|谢谢|你叫什么|你能做什么)");

    /** 复杂问题特征：多实体、对比、先后依赖、条件组合 */
    private static final Pattern COMPLEX_HINT = Pattern.compile(
            "(并且|同时|然后|再|接着|之后|对比|比较|分别|各自|如果|假如|哪些.*需要|分别是多少|"
                    + "第一步|先.*再|所有.*和|A 和 B|哪个)");

    private final ChatService chatService;

    public AgentPlanner(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 规划结果
     */
    @lombok.Data
    public static class Plan {
        /** 是否需要规划（false 时 steps 为空，直接用原问题走循环） */
        private boolean needed;
        /** 计划步骤（3-5 条） */
        private List<String> steps = new ArrayList<>();
        /** 复杂度评估理由（便于排查「为什么这次规划了/没规划」） */
        private String reason;

        /** 渲染成注入提示词的文本 */
        public String render() {
            StringBuilder sb = new StringBuilder();
            sb.append("\n\n[任务执行计划]\n");
            sb.append("这是一个需要多步骤的问题，请按以下计划逐步执行：\n");
            for (int i = 0; i < steps.size(); i++) {
                sb.append(i + 1).append(". ").append(steps.get(i)).append("\n");
            }
            sb.append("每完成一步如果已有足够信息，可以直接给出最终答案，不必走完全部步骤。\n");
            return sb.toString();
        }
    }

    /**
     * 判断是否需要规划，需要则生成计划
     *
     * @param question        用户问题
     * @param forcePlanning   前端是否强制规划（用户勾选「深度思考」之类）
     * @return 规划结果
     */
    public Plan plan(String question, boolean forcePlanning) {
        Plan plan = new Plan();

        // ---------- ① 强制规划 ----------
        if (forcePlanning) {
            plan.setNeeded(true);
            plan.setSteps(generatePlan(question));
            plan.setReason("用户强制要求规划");
            return plan;
        }

        // ---------- ② 规则预判：明显简单 → 不规划 ----------
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) {
            plan.setNeeded(false);
            plan.setReason("空问题");
            return plan;
        }
        if (SIMPLE_PATTERN.matcher(q.toLowerCase()).find() || q.length() <= 12) {
            plan.setNeeded(false);
            plan.setReason("规则判定：短问题/寒暄，无需规划");
            return plan;
        }

        // ---------- ③ 规则预判：明显复杂 → 直接规划 ----------
        if (COMPLEX_HINT.matcher(q).find()) {
            plan.setNeeded(true);
            plan.setSteps(generatePlan(q));
            plan.setReason("规则判定：含多步骤特征词");
            return plan;
        }

        // ---------- ④ 拿不准：调 LLM 判断（成本很低，~50 token） ----------
        Boolean complex = judgeComplexity(q);
        if (complex == null) {
            // LLM 不可用：保守起见不规划（避免因为规划器挂掉拖慢所有请求）
            plan.setNeeded(false);
            plan.setReason("LLM 判断失败，保守不规划");
            return plan;
        }
        plan.setNeeded(complex);
        plan.setReason(complex ? "LLM 判定：复杂" : "LLM 判定：简单");
        if (complex) {
            plan.setSteps(generatePlan(q));
        }
        return plan;
    }

    /**
     * LLM 判断是否需要多步骤
     *
     * @return true/false；失败返回 null
     */
    private Boolean judgeComplexity(String question) {
        try {
            String prompt = "判断下面这个问题是否需要**多步工具调用**才能回答。\n"
                    + "需要多步的情况：涉及多个实体对比、需要先查 A 再查 B、有条件分支。\n"
                    + "不需要的情况：单一查询、闲聊、常识问答。\n"
                    + "只回答 YES 或 NO。\n\n"
                    + "问题：" + question;
            ChatService.ChatResponse resp = chatService.chat(List.of(
                    ChatService.ChatMessage.system("你只回答 YES 或 NO。"),
                    ChatService.ChatMessage.user(prompt)));
            String content = resp.getContent() == null ? "" : resp.getContent().trim().toUpperCase();
            if (content.contains("YES")) {
                return true;
            }
            if (content.contains("NO")) {
                return false;
            }
            return null;
        } catch (Exception e) {
            log.warn("[judgeComplexity][失败，保守不规划]", e);
            return null;
        }
    }

    /**
     * 生成执行计划
     *
     * @return 3-5 步；失败返回通用计划（不抛异常——规划失败不该阻断问答）
     */
    private List<String> generatePlan(String question) {
        try {
            String prompt = "为下面这个问题制定工具调用计划（最多 " + MAX_STEPS + " 步）。\n"
                    + "每步一句话，说明要做什么、用哪个工具（如果有）。\n"
                    + "只输出编号列表，不要任何前后解释。\n\n"
                    + "可用工具：search_knowledge_base（查规范）、query_project（查项目）、"
                    + "query_material_stock（查库存）、query_requisition（查申领单）\n\n"
                    + "问题：" + question;

            ChatService.ChatResponse resp = chatService.chat(List.of(
                    ChatService.ChatMessage.system("你是任务规划助手，只输出编号步骤列表。"),
                    ChatService.ChatMessage.user(prompt)));

            String content = resp.getContent() == null ? "" : resp.getContent().trim();
            List<String> steps = parseSteps(content);
            if (steps.isEmpty()) {
                return defaultPlan(question);
            }
            return steps;
        } catch (Exception e) {
            log.warn("[generatePlan][LLM 失败，用通用计划]", e);
            return defaultPlan(question);
        }
    }

    /** 从模型输出里解析编号列表 */
    List<String> parseSteps(String content) {
        List<String> steps = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return steps;
        }
        for (String line : content.split("\n")) {
            String t = line.trim();
            // 匹配 "1." "1、" "1)" "1 " 开头
            t = t.replaceFirst("^\\d+\\s*[.、)]\\s*", "").trim();
            if (!t.isEmpty() && t.length() > 3) {
                steps.add(t);
            }
            if (steps.size() >= MAX_STEPS) {
                break;
            }
        }
        return steps;
    }

    private List<String> defaultPlan(String question) {
        List<String> steps = new ArrayList<>();
        steps.add("明确问题涉及哪些业务数据或规范");
        steps.add("用对应工具查询所需信息");
        steps.add("整合结果，给出结论");
        return steps;
    }
}
