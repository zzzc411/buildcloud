package com.buildcloud.ai.service.eval;

import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.qa.QaAnswer;
import com.buildcloud.ai.service.qa.QaService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 评测运行器（W7-P5）
 *
 * <h3>判分规则（可解释、可复现）</h3>
 * <table>
 *   <tr><th>用例类型</th><th>判对条件</th></tr>
 *   <tr><td>问答型</td><td>未拒答 <b>且</b> 答案包含全部期望关键词</td></tr>
 *   <tr><td>拒答型</td><td>被拒答 <b>或</b> 模型明确说无法回答</td></tr>
 * </table>
 *
 * <p>为什么用「全部关键词命中」而不是模糊匹配：评测必须**可复现、可解释**。
 * 失败时能直接看出「漏了哪个词」，从而区分是检索问题还是生成问题——这是调参的前提。</p>
 *
 * <h3>成本控制</h3>
 * <p>每题都会真实调用 embedding + chat。20 题 × (题目向量 ~30 token + 回答 ~300 token)
 * ≈ 6600 token。embedding 部分约 ¥0.0008，chat 在免费额度内。
 * 评测是**低频操作**（调参时才跑），这个消耗可接受。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class EvalRunner {

    private final QaService qaService;
    private final AiProperties aiProperties;

    public EvalRunner(QaService qaService, AiProperties aiProperties) {
        this.qaService = qaService;
        this.aiProperties = aiProperties;
    }

    /**
     * 跑一轮评测
     *
     * @param batchNo 批次号（用于记录到实验表）
     * @param cases   用例列表
     * @param docIds  限定知识库文档范围
     * @param tenantId 租户
     * @return 评测报告
     */
    public EvalModels.EvalReport run(String batchNo, List<EvalModels.EvalCase> cases,
                                     List<Long> docIds, Long tenantId) {
        EvalModels.EvalReport report = new EvalModels.EvalReport();
        report.setBatchNo(batchNo);
        report.setConfig(snapshotConfig());
        report.setTotalCases(cases.size());

        long startAll = System.currentTimeMillis();
        int passed = 0;
        int totalPrompt = 0;
        int totalCompletion = 0;

        for (EvalModels.EvalCase evalCase : cases) {
            EvalModels.EvalResult result = runOne(evalCase, docIds, tenantId);
            report.getResults().add(result);
            if (result.isPassed()) {
                passed++;
            }
            totalPrompt += result.getPromptTokens();
            totalCompletion += result.getCompletionTokens();
            log.info("[eval][{}/{}] id={} passed={} rejected={} hits={} missed={} tokens={}",
                    report.getResults().size(), cases.size(), evalCase.getId(),
                    result.isPassed(), result.isRejected(),
                    result.getHitKeywords(), result.getMissedKeywords(),
                    result.getPromptTokens() + result.getCompletionTokens());
        }

        report.setPassedCases(passed);
        report.setAccuracy(cases.isEmpty() ? 0 : (double) passed / cases.size());
        report.setTotalPromptTokens(totalPrompt);
        report.setTotalCompletionTokens(totalCompletion);
        report.setTotalLatencyMs(System.currentTimeMillis() - startAll);
        report.setAvgLatencyMs(cases.isEmpty() ? 0 : report.getTotalLatencyMs() / cases.size());

        log.info("[eval][完成] batch={} accuracy={}/{}={}% tokens={} avgLatency={}ms config=[{}]",
                batchNo, passed, cases.size(), String.format("%.1f", report.getAccuracy() * 100),
                report.totalTokens(), report.getAvgLatencyMs(), report.getConfig().summary());
        return report;
    }

    /**
     * 跑单条用例并判分
     */
    private EvalModels.EvalResult runOne(EvalModels.EvalCase evalCase,
                                         List<Long> docIds, Long tenantId) {
        EvalModels.EvalResult result = new EvalModels.EvalResult();
        result.setCaseId(evalCase.getId());
        result.setQuestion(evalCase.getQuestion());

        long start = System.currentTimeMillis();
        QaAnswer answer;
        try {
            answer = qaService.answer(evalCase.getQuestion(), tenantId, docIds);
        } catch (Exception e) {
            // 单条失败不中断整轮：记录为不通过，继续跑剩下的（评测要能跑完才算有用）
            result.setPassed(false);
            result.setFailReason("调用异常：" + e.getMessage());
            result.setLatencyMs(System.currentTimeMillis() - start);
            return result;
        }
        result.setLatencyMs(System.currentTimeMillis() - start);

        result.setAnswer(answer.getContent());
        result.setRejected(Boolean.TRUE.equals(answer.getRejected()));
        result.setPromptTokens(answer.getPromptTokens() == null ? 0 : answer.getPromptTokens());
        result.setCompletionTokens(answer.getCompletionTokens() == null ? 0 : answer.getCompletionTokens());
        result.setRefCount(answer.getReferences() == null ? 0 : answer.getReferences().size());
        result.setTopScore(answer.getRetrieval() == null || answer.getRetrieval().getTopScore() == null
                ? 0 : answer.getRetrieval().getTopScore());

        String content = answer.getContent() == null ? "" : answer.getContent();

        // ---------- 判分 ----------
        if (evalCase.isExpectRejected()) {
            // 拒答型：模型以**任何合理方式**表示「资料不足以回答」都算对。
            //
            // 【W7-P5 修正】原来用固定措辞白名单（"无法回答"/"没有找到"），漏掉了真实模型
            // 的多种自然表达。实测 Q18 的回答是：
            //   「根据您提供的参考资料，其中未包含任何关于编程或算法实现的内容，
            //     因此无法依据这些资料回答「如何用 Python 写一个快速排序算法」的问题。」
            // ——这是**完全正确**的拒答，却因为「未包含」不在白名单里被判错。
            //
            // 教训：判分逻辑不能用「措辞模板」去卡自然语言输出。改为**多组关键词任一命中**，
            // 覆盖「无法/不能 + 回答」「未包含/没有相关 + 资料」等常见表达。
            boolean properlyRejected = result.isRejected() || looksLikeRefusal(content);
            result.setPassed(properlyRejected);
            if (!properlyRejected) {
                result.setFailReason("本应拒答但模型给出了具体回答（幻觉风险），实际：" + abbreviate(content, 100));
            }
            return result;
        }

        // 问答型：必须未拒答，且命中全部关键词
        if (result.isRejected()) {
            result.setPassed(false);
            result.setFailReason("本应回答却拒答了（检索失败或阈值过高）");
            return result;
        }

        List<String> hit = new ArrayList<>();
        List<String> missed = new ArrayList<>();
        for (String keyword : evalCase.getExpectedKeywords()) {
            if (content.contains(keyword)) {
                hit.add(keyword);
            } else {
                missed.add(keyword);
            }
        }
        result.setHitKeywords(hit);
        result.setMissedKeywords(missed);

        if (missed.isEmpty()) {
            result.setPassed(true);
        } else {
            result.setPassed(false);
            result.setFailReason("答案缺少关键词 " + missed + "，实际：" + abbreviate(content, 100));
        }
        return result;
    }

    /**
     * 快照当前配置（写进报告，用于不同参数下的对比）
     */
    private EvalModels.EvalConfig snapshotConfig() {
        EvalModels.EvalConfig cfg = new EvalModels.EvalConfig();
        cfg.setEmbeddingModel(aiProperties.getEmbedding().getModel());
        cfg.setEmbeddingDimension(aiProperties.getEmbedding().getDimension());
        cfg.setChunkSize(aiProperties.getChunk().getSize());
        cfg.setChunkOverlap(aiProperties.getChunk().getOverlap());
        cfg.setVectorTopK(aiProperties.getRetrieval().getVectorTopK());
        cfg.setKeywordTopK(aiProperties.getRetrieval().getKeywordTopK());
        cfg.setFinalTopK(aiProperties.getRetrieval().getFinalTopK());
        cfg.setVectorWeight(aiProperties.getRetrieval().getVectorWeight());
        cfg.setKeywordWeight(aiProperties.getRetrieval().getKeywordWeight());
        cfg.setRejectThreshold(aiProperties.getRetrieval().getRejectThreshold());
        cfg.setNeighborExpand(Boolean.TRUE.equals(aiProperties.getRetrieval().getNeighborExpand()));
        cfg.setChatModel(aiProperties.getChat().getModel());
        return cfg;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /**
     * 判断一段文本是否是「资料不足、无法回答」的拒答表达
     *
     * <p>为什么用多组关键词而不是精确匹配：详见调用处注释（Q18 的教训）。
     * 这里刻意**宽松**——把合格的拒答误判为「幻觉」的代价，比漏掉真正幻觉的代价小得多：
     * 前者会让人去调一个没问题的阈值，后者会让编造的规范条文上线。</p>
     *
     * <p><b>但宽松不等于无条件通过</b>：必须满足「表达了无法回答」或「明确指出资料不含该内容」，
     * 不能因为「回答里出现『资料』两个字」就算拒答。</p>
     */
    static boolean looksLikeRefusal(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        // 第一类：明确表达「无法 / 不能 ... 回答（或答复）」
        boolean saysCannotAnswer = (content.contains("无法") || content.contains("不能"))
                && (content.contains("回答") || content.contains("答复") || content.contains("给出"));
        // 第二类：明确指出「资料不含 / 未包含 / 没有相关」该内容
        boolean saysNoRelevantInfo =
                (content.contains("未包含") || content.contains("不包含") || content.contains("没有")
                        || content.contains("未涉及") || content.contains("未提及"))
                        && (content.contains("资料") || content.contains("参考") || content.contains("文档"));
        // 第三类：明确说「不在知识库范围 / 与问题无关」
        boolean saysOutOfScope = content.contains("不在") && content.contains("范围");
        return saysCannotAnswer || saysNoRelevantInfo || saysOutOfScope;
    }
}
