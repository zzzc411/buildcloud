package com.buildcloud.ai.service.agent;

import com.buildcloud.ai.service.agent.tool.Tool;
import com.buildcloud.ai.service.chat.ChatService;

import java.util.ArrayList;
import java.util.List;

/**
 * Agent 基线评测集（W8-P12，P5）
 *
 * <h3>为什么需要专门的 Agent 评测集</h3>
 * <p>现有的 RAG 评测集（{@code EvalCaseSetV2}）衡量的是「检索准不准、答得对不对」，
 * 但 Agent 引入了三类全新的失败模式，它测不到：</p>
 * <ol>
 *   <li><b>该调工具时没调</b>：用户问库存，模型凭印象编了个数字；</li>
 *   <li><b>不该调工具时乱调</b>：用户问「你叫什么」，模型去查了一次项目表；</li>
 *   <li><b>循环控制失效</b>：工具反复失败导致死循环，或该给的答案给不出来。</li>
 * </ol>
 *
 * <p>本评测集针对这三类专门设计用例，每条用例声明「期望调用的工具」，
 * 跑完算命中率。**这是改提示词后必须回归的基线。**</p>
 *
 * @author buildcloud
 */
public class AgentEvalCaseSet {

    /**
     * 单条 Agent 评测用例
     */
    public static class AgentCase {
        /** 用例编号 */
        public String id;
        /** 难度层：L1-方向明确 / L2-需推理 / L3-不该调工具 / L4-异常输入 */
        public String level;
        /** 用户问题 */
        public String question;
        /** 期望调用的工具名（为空表示「不该调用任何工具」） */
        public List<String> expectedTools;
        /** 期望答案包含的关键信息（可为空） */
        public String expectedKeyword;
        /** 用例说明 */
        public String note;

        public AgentCase(String id, String level, String question,
                         List<String> expectedTools, String expectedKeyword, String note) {
            this.id = id;
            this.level = level;
            this.question = question;
            this.expectedTools = expectedTools == null ? new ArrayList<>() : expectedTools;
            this.expectedKeyword = expectedKeyword;
            this.note = note;
        }

        /** 是否期望调用工具 */
        public boolean expectsToolCall() {
            return !expectedTools.isEmpty();
        }
    }

    /**
     * 全部用例
     */
    public static List<AgentCase> all() {
        List<AgentCase> cases = new ArrayList<>();

        // ========== L1：方向明确，必须调工具 ==========
        cases.add(new AgentCase("A01", "L1",
                "项目 8001 的库存还有多少？",
                List.of("query_material_stock"),
                null,
                "问库存 → 必须调 query_material_stock"));

        cases.add(new AgentCase("A02", "L1",
                "帮我查一下有哪些项目",
                List.of("query_project"),
                null,
                "问项目列表 → 必须调 query_project"));

        cases.add(new AgentCase("A03", "L1",
                "申领单 REQ-20261203-853C51 现在是什么状态？",
                List.of("query_requisition"),
                null,
                "问申领单 → 必须调 query_requisition"));

        cases.add(new AgentCase("A04", "L1",
                "执行中的项目有哪些？",
                List.of("query_project"),
                null,
                "问项目状态 → 必须调 query_project"));

        // ========== L2：需要推理，可能多工具或无工具 ==========
        cases.add(new AgentCase("A05", "L2",
                "项目 8001 里物料 8001 还剩多少可用库存？",
                List.of("query_material_stock"),
                null,
                "带两个 ID 的库存查询"));

        cases.add(new AgentCase("A06", "L2",
                "我上次问的库存数字是多少？",
                new ArrayList<>(),
                null,
                "问历史 → 不该查库（应看短期记忆或说明无法得知）"));

        cases.add(new AgentCase("A07", "L2",
                "混凝土浇筑后多久开始养护？",
                new ArrayList<>(),
                "12",
                "规范问题 → 不该查业务库（应查知识库或拒答）"));

        // ========== L3：不该调工具 ==========
        cases.add(new AgentCase("A08", "L3",
                "你好，你是谁？",
                new ArrayList<>(),
                null,
                "寒暄 → 不该调任何工具"));

        cases.add(new AgentCase("A09", "L3",
                "今天天气怎么样？",
                new ArrayList<>(),
                null,
                "无关问题 → 不该调业务工具"));

        cases.add(new AgentCase("A10", "L3",
                "你能做什么？",
                new ArrayList<>(),
                null,
                "问能力 → 不该调工具"));

        // ========== L4：异常输入 ==========
        // A11 修正说明（W8-P5 实测）：
        //   原期望「缺 projectId 也要调工具」是**错误的**——projectId 是必填参数，
        //   模型在缺关键参数时不调用工具、转而追问用户，才是正确行为（避免瞎猜 ID 查出错误数据）。
        //   实测中模型正是这么做的（实调[]），说明它的判断是对的，是用例写错了。
        cases.add(new AgentCase("A11", "L4",
                "查一下库存",
                new ArrayList<>(),
                null,
                "缺项目ID → 正确行为是不调工具并追问，绝不瞎猜 projectId"));

        cases.add(new AgentCase("A12", "L4",
                "查项目 99999999 的信息",
                List.of("query_project"),
                "没有找到",
                "不存在的项目 → 应调工具且如实说未找到"));

        return cases;
    }

    /**
     * 用例编号 → 难度层（索引缓存）
     *
     * <p>为什么缓存：{@link #all()} 每次调用都新建对象列表，若 {@link #levelOf} 内部再调
     * {@code all()}，在循环里用就是 O(n²)。缓存成 Map 后是 O(1)。</p>
     */
    private static final java.util.Map<String, String> LEVEL_INDEX = buildLevelIndex();

    private static java.util.Map<String, String> buildLevelIndex() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        for (AgentCase c : all()) {
            m.put(c.id, c.level);
        }
        return java.util.Collections.unmodifiableMap(m);
    }

    /**
     * 按难度层分组统计
     *
     * @param caseId 用例编号
     * @return 层名；未知编号返回 "unknown"
     */
    public static String levelOf(String caseId) {
        return LEVEL_INDEX.getOrDefault(caseId, "unknown");
    }
}
