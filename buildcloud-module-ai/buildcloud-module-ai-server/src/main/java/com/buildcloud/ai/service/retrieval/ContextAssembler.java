package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.framework.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 上下文组装器（把检索结果拼成提示词）
 *
 * <h3>这是 RAG 效果的关键一环，比检索本身更容易被忽视</h3>
 * <p>检索对了但组装得差，LLM 依然答不对。要点：</p>
 * <ol>
 *   <li><b>编号引用</b>：每段资料带 {@code [1] [2]} 编号，并要求模型回答时用这些编号标注来源。
 *       这是「引用溯源」能落地的前提——模型不标注，我们就不知道它依据哪一段；</li>
 *   <li><b>token 预算</b>：检索 topK 可能带回几万字，必须裁剪到模型能接受且成本可控的量。
 *       超预算时按**分数从低到高**丢块（低分的先丢）；</li>
 *   <li><b>指令与资料分离</b>：system 里先给指令，再用清晰分隔符放资料，
 *       避免模型把资料内容当成指令执行（提示词注入的基本防护）；</li>
 *   <li><b>拒答契约</b>：明确告诉模型「资料不含答案时就说不知道」，
 *       这比事后用相似度阈值卡更有效——两者应该**同时**用。</li>
 * </ol>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class ContextAssembler {

    /**
     * 上下文 token 预算上限
     *
     * <p>为什么是 6000：DeepSeek 的上下文窗口很大（64k+），但本项目不需要塞满——
     * ① token 越多越贵；② 太多无关内容会稀释注意力（lost in the middle 现象）；
     * ③ 工程文档一个问题通常 3~5 段就能答。6000 token ≈ 5000 汉字，足够。</p>
     */
    private static final int MAX_CONTEXT_TOKENS = 6000;

    private final AiProperties aiProperties;

    public ContextAssembler(AiProperties aiProperties) {
        this.aiProperties = aiProperties;
    }

    /**
     * 组装提示词
     *
     * @param question 用户问题
     * @param hits     检索命中的块（已按分数降序）
     * @return 提示词（system + user）
     */
    public AssembledPrompt assemble(String question, List<HybridRetriever.FusedHit> hits) {
        List<HybridRetriever.FusedHit> usedHits = new ArrayList<>();
        StringBuilder contextBuilder = new StringBuilder();
        int estimatedTokens = 0;
        int droppedByBudget = 0;

        for (HybridRetriever.FusedHit hit : hits) {
            String content = hit.getContent() == null ? "" : hit.getContent().trim();
            if (content.isEmpty()) {
                continue;
            }
            int chunkTokens = estimateTokens(content);
            if (estimatedTokens + chunkTokens > MAX_CONTEXT_TOKENS && !usedHits.isEmpty()) {
                // 超预算：后面的块（分数更低）全部丢弃
                droppedByBudget = hits.size() - usedHits.size();
                break;
            }
            int refIndex = usedHits.size() + 1;
            contextBuilder.append("[").append(refIndex).append("] ");
            // 标注来源文档（如果可解析）；这里只放编号 + 内容，文档名由上层补
            contextBuilder.append(content).append("\n\n");
            usedHits.add(hit);
            estimatedTokens += chunkTokens;
        }

        String systemPrompt = buildSystemPrompt(contextBuilder.toString());

        // user 消息只放问题本身（资料在 system 里），避免模型混淆"资料"与"指令"
        String userPrompt = question;

        AssembledPrompt result = new AssembledPrompt();
        result.setSystemPrompt(systemPrompt);
        result.setUserPrompt(userPrompt);
        result.setUsedHits(usedHits);
        // 注意：不要再把 estimateTokens(systemPrompt) 加上去——systemPrompt **本身已经包含**
        // contextBuilder 的全部内容，再加一次就是重复计算（W7-P3 实测踩到：算出 12110 而预算只有 6000）。
        // 正确口径 = 已选内容的 token + user 问题的 token（指令模板的固定开销很小，可忽略）。
        result.setEstimatedTokens(estimatedTokens + estimateTokens(userPrompt));
        result.setDroppedByBudget(droppedByBudget);
        log.info("[assemble][上下文组装] hits={} used={} dropped={} estTokens={}",
                hits.size(), usedHits.size(), droppedByBudget, result.getEstimatedTokens());
        return result;
    }

    /**
     * 无检索结果时的提示词（走拒答路径）
     */
    public AssembledPrompt assembleReject(String question, String reason) {
        String systemPrompt = "你是一个建筑工程项目管理系统的知识库助手。\n"
                + "【重要】当前没有找到相关资料（" + reason + "）。\n"
                + "请直接、简洁地告诉用户：根据现有资料无法回答这个问题，"
                + "并建议用户查阅相关制度文件或咨询业务负责人。\n"
                + "**不要**编造答案，**不要**用你的通用知识作答——这是必须遵守的约束。";
        AssembledPrompt result = new AssembledPrompt();
        result.setSystemPrompt(systemPrompt);
        result.setUserPrompt(question);
        result.setUsedHits(List.of());
        result.setEstimatedTokens(estimateTokens(systemPrompt) + estimateTokens(question));
        result.setDroppedByBudget(0);
        return result;
    }

    /**
     * 构造 system 提示词
     */
    private String buildSystemPrompt(String context) {
        return "你是一个建筑工程项目管理系统的知识库助手，基于企业内部的制度、规范、合同文档回答问题。\n\n"
                + "【回答要求】\n"
                + "1. 只依据下面提供的参考资料回答，**不要使用你的通用知识或猜测**；\n"
                + "2. 每个结论后面用方括号标注依据的资料编号，例如「材料进场必须核验合格证[1]」；\n"
                + "3. 如果参考资料中找不到答案，明确说「根据现有资料无法回答这个问题」，**不要编造**；\n"
                + "4. 回答简洁准确，不要复述无关内容；\n"
                + "5. 涉及数字、标准号、时间等关键信息时，原样引用资料中的表述，不要改写。\n\n"
                + "【参考资料】\n"
                + context;
    }

    /**
     * 估算 token 数（中文 1 字 ≈ 1.2 token，英文约 1 词 ≈ 1.3 token，这里统一按字符数 × 1.2 粗估）
     *
     * <p>为什么粗估就够：它只用于「是否超预算」的判断，真正的 token 数由 API 响应的 usage 回填。
     * 为了精确而引入 tokenizer 依赖不值得。</p>
     */
    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (int) Math.ceil(text.length() * 1.2);
    }

    /**
     * 组装后的提示词
     */
    @lombok.Data
    public static class AssembledPrompt {
        private String systemPrompt;
        private String userPrompt;
        /** 实际用到的块（顺序与引用编号 [1][2]... 一致） */
        private List<HybridRetriever.FusedHit> usedHits;
        /** 估算 token 数 */
        private Integer estimatedTokens;
        /** 因超预算被丢弃的块数 */
        private Integer droppedByBudget;
    }
}
