package com.buildcloud.ai.service.agent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 基线评测运行器（W8-P12，P5）
 *
 * <h3>衡量什么</h3>
 * <table border="1">
 *   <tr><th>指标</th><th>含义</th><th>怎么算</th></tr>
 *   <tr><td><b>工具选择准确率</b></td><td>该调工具时调对了没有</td><td>期望工具集合 vs 实际调用集合</td></tr>
 *   <tr><td><b>工具误用率</b></td><td>不该调工具时乱调了没有</td><td>期望为空但实际调了的比例</td></tr>
 *   <tr><td><b>关键信息命中率</b></td><td>答案里有没有关键内容</td><td>答案包含 expectedKeyword</td></tr>
 *   <tr><td><b>降级率</b></td><td>循环是否异常退出</td><td>degraded=true 的比例</td></tr>
 * </table>
 *
 * <p><b>为什么用「工具集合」而不是「精确匹配调用次数」</b>：模型可能合理地多调一次
 * 做交叉验证，或先调项目再调库存。只要**该调的调了**就该算对，否则会把正确行为判成错。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class AgentEvalRunner {

    private final AgentLoopService agentLoopService;

    public AgentEvalRunner(AgentLoopService agentLoopService) {
        this.agentLoopService = agentLoopService;
    }

    /**
     * 单条用例的结果
     */
    public static class CaseResult {
        public String id;
        public String level;
        public String question;
        /** 期望的工具 */
        public List<String> expectedTools;
        /** 实际调用的工具 */
        public List<String> actualTools;
        /** 工具选择是否正确 */
        public boolean toolCorrect;
        /** 关键信息是否命中 */
        public boolean keywordHit;
        /** 是否降级 */
        public boolean degraded;
        /** 迭代次数 */
        public int iterations;
        /** 耗时 */
        public long latencyMs;
        /** 回答摘要 */
        public String answerPreview;
        /** 提示词版本 */
        public String promptVersion;
    }

    /**
     * 跑完整评测集
     *
     * @param tenantId 租户
     * @param userId   用户（用于记忆）
     * @return 评测报告
     */
    public EvalReport runAll(Long tenantId, Long userId) {
        List<AgentEvalCaseSet.AgentCase> cases = AgentEvalCaseSet.all();
        List<CaseResult> results = new ArrayList<>(cases.size());

        log.info("[eval][Agent 基线评测开始 共 {} 例]", cases.size());

        for (AgentEvalCaseSet.AgentCase c : cases) {
            CaseResult r = new CaseResult();
            r.id = c.id;
            r.level = c.level;
            r.question = c.question;
            r.expectedTools = c.expectedTools;

            try {
                AgentLoopService.AgentResult ar = agentLoopService.run(c.question, tenantId, userId, null);
                r.actualTools = extractToolNames(ar);
                r.toolCorrect = matchTools(c.expectedTools, r.actualTools);
                r.keywordHit = c.expectedKeyword == null
                        || (ar.getContent() != null && ar.getContent().contains(c.expectedKeyword));
                r.degraded = ar.isDegraded();
                r.iterations = ar.getIterations();
                r.latencyMs = ar.getLatencyMs();
                r.answerPreview = abbreviate(ar.getContent(), 60);
                r.promptVersion = ar.getPromptVersion();
            } catch (Exception e) {
                log.error("[eval][用例 {} 执行失败]", c.id, e);
                r.actualTools = new ArrayList<>();
                r.toolCorrect = false;
                r.keywordHit = false;
                r.degraded = true;
                r.answerPreview = "执行异常: " + e.getMessage();
            }
            results.add(r);

            log.info("[eval][{}:{}] 工具{} 期望{} 实调{}", r.id, r.level,
                    r.toolCorrect ? "✓" : "✗", c.expectedTools, r.actualTools);
        }

        return buildReport(results);
    }

    // ============================================================ 内部

    private List<String> extractToolNames(AgentLoopService.AgentResult ar) {
        List<String> names = new ArrayList<>();
        if (ar.getToolLogs() != null) {
            for (AgentLoopService.ToolInvocationLog log : ar.getToolLogs()) {
                names.add(log.getName());
            }
        }
        return names;
    }

    /**
     * 工具匹配：期望的每个工具是否都在实际调用里
     *
     * <p>规则：</p>
     * <ul>
     *   <li>期望非空 → 每个期望工具都被调用过（允许额外调用）；</li>
     *   <li>期望为空 → 实际也必须为空（不该调工具时一次都不能调）。</li>
     * </ul>
     */
    boolean matchTools(List<String> expected, List<String> actual) {
        if (expected == null || expected.isEmpty()) {
            return actual == null || actual.isEmpty();
        }
        if (actual == null) {
            return false;
        }
        for (String e : expected) {
            if (!actual.contains(e)) {
                return false;
            }
        }
        return true;
    }

    private EvalReport buildReport(List<CaseResult> results) {
        EvalReport report = new EvalReport();
        report.results = results;
        report.total = results.size();

        int toolOk = 0, degradeCount = 0;
        // 按层分组：先用可变累加器统计，最后转成不可变 LevelStat
        Map<String, int[]> accum = new LinkedHashMap<>();
        for (CaseResult r : results) {
            if (r.toolCorrect) {
                toolOk++;
            }
            if (r.degraded) {
                degradeCount++;
            }
            int[] lv = accum.computeIfAbsent(r.level, k -> new int[3]);
            lv[0]++;
            if (r.toolCorrect) {
                lv[1]++;
            }
            if (r.degraded) {
                lv[2]++;
            }
        }

        // 转成不可变值对象，避免对外暴露可变数组
        Map<String, LevelStat> byLevel = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : accum.entrySet()) {
            int[] v = e.getValue();
            byLevel.put(e.getKey(), new LevelStat(v[0], v[1], v[2]));
        }

        report.toolAccuracy = report.total == 0 ? 0 : (double) toolOk / report.total;
        report.degradeRate = report.total == 0 ? 0 : (double) degradeCount / report.total;

        // 误用率：期望为空但实际调了工具
        long misuseCount = results.stream()
                .filter(r -> (r.expectedTools == null || r.expectedTools.isEmpty())
                        && r.actualTools != null && !r.actualTools.isEmpty())
                .count();
        long noToolCases = results.stream()
                .filter(r -> r.expectedTools == null || r.expectedTools.isEmpty())
                .count();
        report.misuseRate = noToolCases == 0 ? 0 : (double) misuseCount / noToolCases;

        report.byLevel = byLevel;
        // 提示词版本：优先取第一条用例的结果；若为空（如 mock 模型）则标 unknown
        String version = null;
        for (CaseResult r : results) {
            if (r.promptVersion != null && !r.promptVersion.isBlank()) {
                version = r.promptVersion;
                break;
            }
        }
        report.promptVersion = version == null ? "unknown" : version;
        return report;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /**
     * 评测报告
     */
    @lombok.Data
    public static class EvalReport {
        private int total;
        /** 工具选择准确率（0~1） */
        private double toolAccuracy;
        /** 不该调工具时的误用率（0~1，越低越好） */
        private double misuseRate;
        /** 降级率（0~1） */
        private double degradeRate;
        /** 按层统计 */
        private Map<String, LevelStat> byLevel;
        /** 提示词版本 */
        private String promptVersion;
        private List<CaseResult> results;

        /** 渲染成可读文本（写报告/日志用） */
        public String render() {
            StringBuilder sb = new StringBuilder();
            sb.append("========== Agent 基线评测 ==========\n");
            sb.append(String.format("提示词版本: %s%n", promptVersion));
            sb.append(String.format("用例总数: %d%n", total));
            sb.append(String.format("工具选择准确率: %.2f%%%n", toolAccuracy * 100));
            sb.append(String.format("工具误用率:     %.2f%%%n", misuseRate * 100));
            sb.append(String.format("降级率:         %.2f%%%n", degradeRate * 100));
            sb.append("\n分层结果:\n");
            sb.append(String.format("%-16s %8s %10s%n", "难度层", "用例数", "工具正确"));
            for (Map.Entry<String, LevelStat> e : byLevel.entrySet()) {
                LevelStat v = e.getValue();
                sb.append(String.format("%-16s %8d %9.0f%%%n",
                        e.getKey(), v.getTotal(),
                        v.getTotal() == 0 ? 0.0 : (double) v.getToolOk() / v.getTotal() * 100));
            }
            sb.append("\n失败用例:\n");
            boolean anyFail = false;
            for (CaseResult r : results) {
                if (!r.toolCorrect) {
                    anyFail = true;
                    sb.append(String.format("  %s[%s] %s%n    期望%s 实调%s%n",
                            r.id, r.level, r.question, r.expectedTools, r.actualTools));
                }
            }
            if (!anyFail) {
                sb.append("  无\n");
            }
            return sb.toString();
        }
    }

    /**
     * 分层统计（不可变值对象）
     *
     * <p>为什么不用 {@code int[]}：数组是可变的，对外暴露后调用方能改掉报告数据；
     * 且 {@code int[]} 的 {@code equals} 是引用比较，两个内容相同的报告会被判不相等，
     * 将来做提示词 A/B 对比时会出错。</p>
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class LevelStat {
        /** 该层用例数 */
        private final int total;
        /** 该层工具选择正确数 */
        private final int toolOk;
        /** 该层降级数 */
        private final int degrade;
    }
}
