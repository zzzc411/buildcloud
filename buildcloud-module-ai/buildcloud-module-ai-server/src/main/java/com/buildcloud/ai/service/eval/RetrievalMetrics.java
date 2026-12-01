package com.buildcloud.ai.service.eval;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 检索层指标计算（W8，plan-sp-rag-optimization Phase 1）
 *
 * <h3>为什么需要这套指标</h3>
 * <p>W7 只有「答对率」一个指标，问题很严重：</p>
 * <ul>
 *   <li><b>贵</b>：每测一次都要调 LLM，40 题一轮约 32k token；</li>
 *   <li><b>粗</b>：答对率是黑盒结果，无法区分「检索没找到」还是「找到了但模型没说对」；</li>
 *   <li><b>慢</b>：一轮 40 题要 40 秒以上。</li>
 * </ul>
 *
 * <p>本类提供的 5 个指标**全部不调 LLM**，只依赖「检索结果 + 标注」，因此：</p>
 * <ul>
 *   <li><b>零成本</b>：分块、索引、召回、融合、向量库五大层的实验可以随便跑；</li>
 *   <li><b>可归因</b>：Recall 衡量「找没找到」，MRR 衡量「排得准不准」，ContextPrecision
 *       衡量「送进去的有没有噪声」；</li>
 *   <li><b>快</b>：40 题约 2 秒。</li>
 * </ul>
 *
 * <h3>指标定义（写清楚，避免自欺）</h3>
 * <table>
 *   <tr><th>指标</th><th>定义</th><th>取值范围</th><th>解读</th></tr>
 *   <tr><td>Recall@K</td><td>正确的 chunk 是否出现在前 K 个结果里</td><td>0~1</td>
 *       <td>1 = 找到了；0 = 没找到（无论后面怎么排都白搭）</td></tr>
 *   <tr><td>Hit@K</td><td>同 Recall@K，但 K 用最终送入 LLM 的数量</td><td>0~1</td>
 *       <td>直接反映「LLM 能不能看到答案」</td></tr>
 *   <tr><td>MRR</td><td>正确结果排名的倒数平均（1/rank）</td><td>0~1</td>
 *       <td>排第 1 = 1.0，排第 5 = 0.2；衡量排序质量</td></tr>
 *   <tr><td>Precision@K</td><td>前 K 个里有多少是相关的</td><td>0~1</td>
 *       <td>低 = 上下文里塞了噪声，浪费 token 且干扰模型</td></tr>
 *   <tr><td>ContextRecall</td><td>标注必需的 chunk，有多少进了前 K</td><td>0~1</td>
 *       <td>低 = 关键信息缺失，模型必然答不全</td></tr>
 * </table>
 *
 * <h3>「相关」怎么判定</h3>
 * <p>评测用例标注了「期望命中的关键词」。检索结果的 chunk 内容**包含全部关键词**即判定为相关 chunk。
 * 这比"用 LLM 判相关性"便宜得多，也比"按 chunk id 精确匹配"鲁棒（换分块策略后 id 会变）。</p>
 *
 * @author buildcloud
 */
public class RetrievalMetrics {

    /**
     * 计算单题的检索指标
     *
     * @param rankedContents 检索结果（按分数降序的 chunk 正文列表）
     * @param expectedKeywords 该题期望命中的关键词
     * @param hitK 计算 Hit 的 K（通常 = finalTopK）
     * @return 单题指标
     */
    public static CaseMetrics computeCase(List<String> rankedContents,
                                          List<String> expectedKeywords,
                                          int hitK) {
        CaseMetrics m = new CaseMetrics();
        if (expectedKeywords == null || expectedKeywords.isEmpty() || rankedContents == null) {
            // 拒答题不参与检索指标（没有"正确答案在库里"这回事）
            m.setApplicable(false);
            return m;
        }
        m.setApplicable(true);

        // ---- 找第一个"包含全部关键词"的位置 ----
        int firstHitRank = -1;   // 1-based
        for (int i = 0; i < rankedContents.size(); i++) {
            String content = rankedContents.get(i);
            if (content == null) {
                continue;
            }
            boolean containsAll = expectedKeywords.stream().allMatch(content::contains);
            if (containsAll) {
                firstHitRank = i + 1;
                break;
            }
        }

        boolean foundAtAll = firstHitRank > 0;
        // Recall@K（这里 K = 全部候选数，因为我们要看"有没有捞到"）
        m.setRecall(foundAtAll ? 1.0 : 0.0);
        // Hit@hitK：是否在前 hitK 内
        m.setHit(foundAtAll && firstHitRank <= hitK ? 1.0 : 0.0);
        // MRR
        m.setReciprocalRank(foundAtAll ? 1.0 / firstHitRank : 0.0);
        m.setFirstHitRank(firstHitRank);

        // ---- Precision@hitK：前 hitK 里有几个相关 ----
        int relevantInTopK = 0;
        int upTo = Math.min(hitK, rankedContents.size());
        for (int i = 0; i < upTo; i++) {
            String content = rankedContents.get(i);
            if (content != null && expectedKeywords.stream().allMatch(content::contains)) {
                relevantInTopK++;
            }
        }
        m.setPrecision(upTo == 0 ? 0.0 : (double) relevantInTopK / upTo);
        m.setRelevantInTopK(relevantInTopK);

        return m;
    }

    /**
     * 汇总多题指标（只统计 applicable 的题，即非拒答题）
     *
     * @param caseMetrics 逐题指标
     * @param hitK        Hit 的 K
     * @return 汇总
     */
    public static Aggregate aggregate(List<CaseMetrics> caseMetrics, int hitK) {
        List<CaseMetrics> applicable = caseMetrics.stream().filter(CaseMetrics::isApplicable).toList();
        Aggregate agg = new Aggregate();
        agg.setTotalCases(caseMetrics.size());
        agg.setApplicableCases(applicable.size());
        agg.setHitK(hitK);
        if (applicable.isEmpty()) {
            return agg;
        }
        double recall = applicable.stream().mapToDouble(CaseMetrics::getRecall).average().orElse(0);
        double hit = applicable.stream().mapToDouble(CaseMetrics::getHit).average().orElse(0);
        double mrr = applicable.stream().mapToDouble(CaseMetrics::getReciprocalRank).average().orElse(0);
        double precision = applicable.stream().mapToDouble(CaseMetrics::getPrecision).average().orElse(0);
        // ContextRecall 用 Precision 的补集不可靠，这里用「Recall 中有多少进 topK」近似
        long foundAndInTopK = applicable.stream().filter(m -> m.getHit() > 0).count();
        double contextRecall = applicable.isEmpty() ? 0 : (double) foundAndInTopK / applicable.size();

        agg.setRecall(round4(recall));
        agg.setHit(round4(hit));
        agg.setMrr(round4(mrr));
        agg.setPrecision(round4(precision));
        agg.setContextRecall(round4(contextRecall));
        return agg;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /**
     * 单题指标
     */
    @Data
    public static class CaseMetrics {
        /** 是否参与统计（拒答题为 false） */
        private boolean applicable;
        /** 是否检索到（0/1） */
        private double recall;
        /** 是否在前 hitK 内（0/1） */
        private double hit;
        /** 倒数排名 1/rank */
        private double reciprocalRank;
        /** 前 hitK 的精确率 */
        private double precision;
        /** 首次命中排名（1-based，-1 表示未命中） */
        private int firstHitRank = -1;
        /** 前 hitK 里相关 chunk 数 */
        private int relevantInTopK;
    }

    /**
     * 汇总指标
     */
    @Data
    public static class Aggregate {
        private int totalCases;
        /** 参与统计的题数（排除拒答） */
        private int applicableCases;
        private int hitK;
        /** 召回率：检索到的比例 */
        private double recall;
        /** 命中率：前 hitK 内含答案的比例 */
        private double hit;
        /** MRR：排序质量 */
        private double mrr;
        /** 精确率：前 hitK 内相关内容的占比 */
        private double precision;
        /** 上下文召回：答案进入 topK 的比例 */
        private double contextRecall;

        public String summary() {
            return String.format("Recall=%.2f%% Hit@%d=%.2f%% MRR=%.4f Prec=%.2f%% CtxRecall=%.2f%% (%d/%d题)",
                    recall * 100, hitK, hit * 100, mrr, precision * 100, contextRecall * 100,
                    applicableCases, totalCases);
        }
    }

    private RetrievalMetrics() {
    }
}
