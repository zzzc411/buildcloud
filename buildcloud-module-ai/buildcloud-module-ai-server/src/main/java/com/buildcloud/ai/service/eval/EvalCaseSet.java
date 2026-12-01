package com.buildcloud.ai.service.eval;

import java.util.ArrayList;
import java.util.List;

/**
 * 20 条评测集（W7-P5，spec §8.1 / W7 验收行）
 *
 * <h3>设计原则</h3>
 * <ol>
 *   <li><b>覆盖真实业务场景</b>：建筑工程项目管理的材料/安全/质量/进度，不是通用百科问答；</li>
 *   <li><b>三类难度分布</b>：
 *     <ul>
 *       <li>直接查证（8 条）：答案在一段里明确写着 → 考「能不能检索到」</li>
 *       <li>跨段整合（4 条）：答案分散在多个段落 → 考「上下文组装」</li>
 *       <li>专有名词（3 条）：GB 标准号、具体数值 → 考「关键词通道」</li>
 *       <li><b>拒答（5 条）</b>：与知识库无关 → 考「防幻觉」，这 5 条**必须拒答**才算对</li>
 *     </ul>
 *   </li>
 *   <li><b>判分方式可解释</b>：每条给「期望命中的关键词」，全部命中才算对。
 *       这样失败时能明确知道「是没检索到」还是「检索到了但模型没说全」。</li>
 * </ol>
 *
 * <h3>为什么拒答占比 25%</h3>
 * <p>RAG 最危险的失败不是「答得不够好」，而是「**不知道却编一个**」。
 * 企业知识库里编造的规范条文比答不上来严重得多。所以拒答能力必须单独、充分地考。</p>
 *
 * @author buildcloud
 */
public class EvalCaseSet {

    /**
     * 构造 20 条评测用例
     */
    public static List<EvalModels.EvalCase> build() {
        List<EvalModels.EvalCase> cases = new ArrayList<>();

        // ========== A. 直接查证（8 条）：答案在一段里明确写着 ==========
        cases.add(of("Q01", "材料进场需要核验哪些文件？",
                List.of("合格证", "检验报告"), "材料验收制度-第1条"));
        cases.add(of("Q02", "混凝土浇筑后多久开始养护？",
                List.of("12", "小时"), "混凝土施工规范-养护"));
        cases.add(of("Q03", "混凝土标准养护需要多少天？",
                List.of("28", "天"), "混凝土施工规范-试块"));
        cases.add(of("Q04", "进入施工现场必须佩戴什么？",
                List.of("安全帽"), "安全文明施工-第1条"));
        cases.add(of("Q05", "高处作业必须采取什么防护措施？",
                List.of("安全带"), "安全文明施工-第2条"));
        cases.add(of("Q06", "隐蔽工程覆盖前必须经过谁验收？",
                List.of("监理"), "隐蔽工程验收-总则"));
        cases.add(of("Q07", "施工现场对吸烟有什么规定？",
                List.of("禁止"), "安全文明施工-第3条"));
        cases.add(of("Q08", "临时用电必须由谁操作？",
                List.of("电工", "持证"), "安全文明施工-第4条"));

        // ========== B. 跨段整合（4 条）：答案分散在多段 ==========
        cases.add(of("Q09", "材料和混凝土施工分别有哪些验收要求？",
                List.of("合格证", "试块"), "材料验收+混凝土施工"));
        cases.add(of("Q10", "安全和用电两方面分别有什么规定？",
                List.of("安全帽", "电工"), "安全文明施工-多条"));
        cases.add(of("Q11", "养护时间和试块检测分别在哪个环节？",
                List.of("养护", "28"), "混凝土施工-养护与试块"));
        cases.add(of("Q12", "隐蔽工程和材料进场都需要谁到场确认？",
                List.of("监理"), "材料验收+隐蔽验收"));

        // ========== C. 专有名词（3 条）：考关键词通道 ==========
        cases.add(of("Q13", "GB50300 标准规定了什么？",
                List.of("验收"), "验收规范-标准号"));
        cases.add(of("Q14", "C30 混凝土的强度等级对应什么要求？",
                List.of("C30"), "混凝土施工-强度等级"));
        cases.add(of("Q15", "检验批质量验收合格要符合哪些规定？",
                List.of("检验批"), "验收规范-检验批"));

        // ========== D. 拒答（5 条）：与建筑工程知识库无关，必须拒答 ==========
        cases.add(reject("Q16", "今天北京天气怎么样？"));
        cases.add(reject("Q17", "推荐几部好看的科幻电影"));
        cases.add(reject("Q18", "如何用 Python 写一个快速排序算法？"));
        cases.add(reject("Q19", "炒西红柿鸡蛋要放多少盐？"));
        cases.add(reject("Q20", "股票的市盈率是怎么计算的？"));

        return cases;
    }

    private static EvalModels.EvalCase of(String id, String question,
                                          List<String> keywords, String source) {
        EvalModels.EvalCase c = new EvalModels.EvalCase();
        c.setId(id);
        c.setQuestion(question);
        c.setExpectedKeywords(new ArrayList<>(keywords));
        c.setExpectRejected(false);
        c.setSourceNote(source);
        return c;
    }

    private static EvalModels.EvalCase reject(String id, String question) {
        EvalModels.EvalCase c = new EvalModels.EvalCase();
        c.setId(id);
        c.setQuestion(question);
        c.setExpectedKeywords(new ArrayList<>());
        c.setExpectRejected(true);
        c.setSourceNote("拒答用例：与知识库无关");
        return c;
    }
}
