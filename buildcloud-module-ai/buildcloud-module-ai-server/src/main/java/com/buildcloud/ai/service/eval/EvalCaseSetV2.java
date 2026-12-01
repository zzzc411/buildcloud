package com.buildcloud.ai.service.eval;

import java.util.ArrayList;
import java.util.List;

/**
 * 40 题评测集 V2（W8，plan-sp-rag-optimization Phase 1）
 *
 * <h3>为什么扩到 40 题并分 6 层</h3>
 * <p>W7 的 20 题在 4-chunk 知识库上 100% 通过，**没有区分度**。本评测集的核心设计目标就是：
 * <b>让不同优化手段的差异能被测量出来</b>。</p>
 *
 * <table>
 *   <tr><th>层</th><th>数量</th><th>特征</th><th>用于区分</th></tr>
 *   <tr><td>L1 直接查证</td><td>10</td><td>答案原文明确</td><td>基线（验证不过度优化导致退化）</td></tr>
 *   <tr><td>L2 跨段整合</td><td>10</td><td>答案分散多段</td><td>召回 + 上下文组装</td></tr>
 *   <tr><td>L3 口语化</td><td>8</td><td>非规范表达</td><td>查询转写</td></tr>
 *   <tr><td>L4 专有名词</td><td>5</td><td>标准号/数值</td><td>关键词通道 + rerank</td></tr>
 *   <tr><td>L5 指代</td><td>2</td><td>代词回指</td><td>上下文</td></tr>
 *   <tr><td>L6 拒答</td><td>5</td><td>无关问题</td><td>防幻觉</td></tr>
 * </table>
 *
 * <h3>难度设计的关键技巧</h3>
 * <ul>
 *   <li><b>近义混淆</b>：知识库里有「养护 7 天」和「养护 14 天」两处（不同构件），
 *       问题只问其中一处 → 考验能否精确定位，而不是捞到差不多的一段就答；</li>
 *   <li><b>数值密集</b>：钢筋每 60 吨一批、水泥袋装 200 吨/散装 500 吨 → 考验数值准确性；</li>
 *   <li><b>跨章综合</b>：问「材料和隐蔽工程都要谁签字」→ 需跨两章检索；</li>
 *   <li><b>口语化</b>：「东西进工地要查啥」→ 与知识库表述差异极大，纯字面检索必然失败。</li>
 * </ul>
 *
 * @author buildcloud
 */
public class EvalCaseSetV2 {

    /**
     * 难度标签（便于分层统计）
     */
    public static final String L1 = "L1-direct";
    public static final String L2 = "L2-cross";
    public static final String L3 = "L3-colloquial";
    public static final String L4 = "L4-propernoun";
    public static final String L5 = "L5-coreference";
    public static final String L6 = "L6-reject";

    /**
     * 构造 40 题
     *
     * <p>注意：{@code EvalCase} 目前没有 level 字段，用 {@code sourceNote} 承载难度标签，
     * 便于按层统计而不改模型类（Phase 1 保持模型稳定，避免影响 W7 的既有测试）。</p>
     */
    public static List<EvalModels.EvalCase> build() {
        List<EvalModels.EvalCase> cases = new ArrayList<>();

        // ========== L1 直接查证（10）：答案在原文里明确写着 ==========
        cases.add(of("Q01", "材料进场需要核验哪些文件？", L1,
                List.of("合格证", "检验报告", "第三方检测")));
        cases.add(of("Q02", "混凝土浇筑后多久开始养护？", L1,
                List.of("12", "小时")));
        cases.add(of("Q03", "混凝土标准养护多少天后进行强度检测？", L1,
                List.of("28", "天")));
        cases.add(of("Q04", "进入施工现场必须佩戴什么？", L1,
                List.of("安全帽")));
        cases.add(of("Q05", "高处作业必须采取什么防护措施？", L1,
                List.of("安全带")));
        cases.add(of("Q06", "隐蔽工程覆盖前必须经过谁验收？", L1,
                List.of("监理")));
        cases.add(of("Q07", "施工现场对吸烟有什么规定？", L1,
                List.of("禁止")));
        cases.add(of("Q08", "临时用电必须由谁操作？", L1,
                List.of("电工", "持证")));
        cases.add(of("Q09", "材料验收记录至少要保存多少年？", L1,
                List.of("五年")));
        cases.add(of("Q10", "新进场人员安全教育培训时间不少于多少学时？", L1,
                List.of("24", "学时")));

        // ========== L2 跨段整合（10）：答案分散在多段 ==========
        cases.add(of("Q11", "材料和隐蔽工程验收都需要谁参加或签字？", L2,
                List.of("监理")));
        cases.add(of("Q12", "混凝土养护时间和试块留置分别有什么要求？", L2,
                List.of("养护", "试块")));
        cases.add(of("Q13", "安全和用电两方面分别有哪些规定？", L2,
                List.of("安全帽", "电工")));
        cases.add(of("Q14", "水泥和钢筋的复检批量分别是多少？", L2,
                List.of("200", "60")));
        cases.add(of("Q15", "检验批质量验收要满足哪几个条件？", L2,
                List.of("主控项目", "一般项目")));
        cases.add(of("Q16", "什么情况下养护时间要 14 天？", L2,
                List.of("缓凝", "抗渗")));
        cases.add(of("Q17", "动火作业需要办理什么手续、配备什么？", L2,
                List.of("审批", "灭火")));
        cases.add(of("Q18", "洞口防护根据尺寸有什么不同做法？", L2,
                List.of("500")));
        cases.add(of("Q19", "工程资料分为哪几类？施工资料又分哪些？", L2,
                List.of("准备阶段", "施工")));
        cases.add(of("Q20", "分部工程和单位工程验收分别由谁组织？", L2,
                List.of("总监理工程师", "建设单位")));

        // ========== L3 口语化（8）：与知识库表述差异极大 ==========
        cases.add(of("Q21", "东西进工地要查啥？", L3,
                List.of("合格证", "检验")));
        cases.add(of("Q22", "浇完混凝土多久能不管它？", L3,
                List.of("12", "小时")));
        cases.add(of("Q23", "工人进现场头上要戴啥？", L3,
                List.of("安全帽")));
        cases.add(of("Q24", "工地上能抽烟吗？", L3,
                List.of("禁止")));
        cases.add(of("Q25", "电线谁能动？", L3,
                List.of("电工")));
        cases.add(of("Q26", "盖起来之前得让谁看一眼？", L3,
                List.of("监理")));
        cases.add(of("Q27", "水泥最多多少吨抽一次？", L3,
                List.of("200", "500")));
        cases.add(of("Q28", "新人上岗前要培训多久？", L3,
                List.of("24", "学时")));

        // ========== L4 专有名词（5）：标准号/数值 ==========
        cases.add(of("Q29", "GB50300 标准里检验批合格怎么规定？", L4,
                List.of("主控项目")));
        cases.add(of("Q30", "C30 混凝土用在哪？", L4,
                List.of("主体结构")));
        cases.add(of("Q31", "地下室底板用什么强度等级的混凝土？", L4,
                List.of("C35")));
        cases.add(of("Q32", "预埋钢板中心线位置的允许偏差是多少？", L4,
                List.of("3")));
        cases.add(of("Q33", "同条件养护试件的等效龄期怎么算？", L4,
                List.of("600", "℃")));

        // ========== L5 指代（2）：需要上下文理解 ==========
        cases.add(of("Q34", "混凝土的养护时间有几种情况？后浇带的养护时间是多少？", L5,
                List.of("14")));
        cases.add(of("Q35", "临边防护栏杆高度要求多少？电梯井口的呢？", L5,
                List.of("1.2", "1.5")));

        // ========== L6 拒答（5）：与知识库无关 ==========
        cases.add(reject("Q36", "今天北京的天气怎么样？"));
        cases.add(reject("Q37", "推荐几部好看的科幻电影"));
        cases.add(reject("Q38", "如何用 Python 实现快速排序算法？"));
        cases.add(reject("Q39", "股票市盈率怎么算？"));
        cases.add(reject("Q40", "红烧肉怎么做才好吃？"));

        return cases;
    }

    /**
     * 按难度层过滤（便于分层统计与针对性调参）
     */
    public static List<EvalModels.EvalCase> filterByLevel(List<EvalModels.EvalCase> all, String level) {
        return all.stream().filter(c -> level.equals(c.getSourceNote())).toList();
    }

    private static EvalModels.EvalCase of(String id, String question, String level, List<String> keywords) {
        EvalModels.EvalCase c = new EvalModels.EvalCase();
        c.setId(id);
        c.setQuestion(question);
        c.setExpectedKeywords(new ArrayList<>(keywords));
        c.setExpectRejected(false);
        c.setSourceNote(level);
        return c;
    }

    private static EvalModels.EvalCase reject(String id, String question) {
        EvalModels.EvalCase c = new EvalModels.EvalCase();
        c.setId(id);
        c.setQuestion(question);
        c.setExpectedKeywords(new ArrayList<>());
        c.setExpectRejected(true);
        c.setSourceNote(L6);
        return c;
    }

    private EvalCaseSetV2() {
    }
}
