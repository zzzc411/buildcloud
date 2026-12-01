package com.buildcloud.ai.service.qa;

import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.chat.ChatService;
import com.buildcloud.ai.service.embedding.EmbeddingService;
import com.buildcloud.ai.service.retrieval.ContextAssembler;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * RAG 问答主服务（检索 → 组装 → 生成 → 引用）
 *
 * <h3>完整链路</h3>
 * <pre>
 *   用户问题
 *     → ① 向量化问题（embedding）
 *     → ② 混合检索（向量 + 关键词，融合排序）
 *     → ③ 拒答判断（topScore < 阈值 → 直接拒答，不调 LLM，省钱且防幻觉）
 *     → ④ 上下文组装（编号 + token 预算裁剪）
 *     → ⑤ 调 LLM（流式 / 非流式）
 *     → ⑥ 引用溯源（把 [1][2] 映射回 chunkId）
 * </pre>
 *
 * <h3>为什么拒答要在调 LLM 之前</h3>
 * <p>两道防线分工不同：</p>
 * <ul>
 *   <li><b>检索分数阈值</b>（本处）：问题与知识库根本无关时，直接拒答——**省一次 LLM 调用**，
 *       且不会有幻觉风险；</li>
 *   <li><b>提示词契约</b>（{@link ContextAssembler}）：检索到了但内容不完整时，
 *       让模型自己说「资料不足」。</li>
 * </ul>
 * <p>只用后者不行：模型经常"尽力回答"，宁可编也不说不知道。只用前者也不行：
 * 检索到了边缘相关内容就放行，模型仍然可能编。两者都上才稳。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class QaService {

    private final EmbeddingService embeddingService;
    private final HybridRetriever hybridRetriever;
    private final ContextAssembler contextAssembler;
    private final ChatService chatService;
    private final AiProperties aiProperties;

    public QaService(EmbeddingService embeddingService,
                     HybridRetriever hybridRetriever,
                     ContextAssembler contextAssembler,
                     ChatService chatService,
                     AiProperties aiProperties) {
        this.embeddingService = embeddingService;
        this.hybridRetriever = hybridRetriever;
        this.contextAssembler = contextAssembler;
        this.chatService = chatService;
        this.aiProperties = aiProperties;
    }

    /**
     * 问答（非流式，评测与大模型对比用）
     *
     * @param question 用户问题
     * @param tenantId 租户编号
     * @param docIds   限定文档范围（null = 全库）
     * @return 问答结果（含引用）
     */
    public QaAnswer answer(String question, Long tenantId, List<Long> docIds) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        long start = System.currentTimeMillis();

        // ---------- ① 问题向量化 ----------
        float[] queryVector = embeddingService.embed(question);

        // ---------- ② 混合检索 ----------
        HybridRetriever.RetrievalResult retrieval =
                hybridRetriever.retrieve(queryVector, question, tenantId, docIds);

        // ---------- ③ 拒答判断（检索侧） ----------
        if (retrieval.isEmpty() || Boolean.TRUE.equals(retrieval.getRejected())) {
            ContextAssembler.AssembledPrompt prompt = contextAssembler.assembleReject(
                    question, "检索相关度不足（最高分 "
                            + String.format("%.3f", retrieval.getTopScore())
                            + " < 阈值 " + aiProperties.getRetrieval().getRejectThreshold() + "）");
            ChatService.ChatResponse resp = chatService.chat(toMessages(prompt));

            QaAnswer answer = new QaAnswer();
            answer.setContent(resp.getContent());
            answer.setRejected(true);
            answer.setRejectReason("检索相关度低于阈值");
            answer.setReferences(List.of());
            answer.setRetrieval(retrieval);
            answer.setPromptTokens(resp.getPromptTokens());
            answer.setCompletionTokens(resp.getCompletionTokens());
            answer.setLatencyMs(System.currentTimeMillis() - start);
            answer.setModel(chatService.modelName());
            log.info("[answer][拒答] question={} topScore={}",
                    abbreviate(question), retrieval.getTopScore());
            return answer;
        }

        // ---------- ④ 上下文组装 ----------
        ContextAssembler.AssembledPrompt prompt =
                contextAssembler.assemble(question, retrieval.getHits());

        // ---------- ⑤ 调 LLM ----------
        ChatService.ChatResponse resp = chatService.chat(toMessages(prompt));

        // ---------- ⑥ 引用溯源 ----------
        List<QaAnswer.Reference> refs = buildReferences(prompt.getUsedHits());

        QaAnswer answer = new QaAnswer();
        answer.setContent(resp.getContent());
        answer.setRejected(false);
        answer.setReferences(refs);
        answer.setRetrieval(retrieval);
        answer.setPromptTokens(resp.getPromptTokens());
        answer.setCompletionTokens(resp.getCompletionTokens());
        answer.setLatencyMs(System.currentTimeMillis() - start);
        answer.setModel(chatService.modelName());
        log.info("[answer][完成] question={} refs={} tokens={} elapsed={}ms",
                abbreviate(question), refs.size(), resp.totalTokens(), answer.getLatencyMs());
        return answer;
    }

    /**
     * 问答（流式，面向用户）
     *
     * <h3>设计要点</h3>
     * <ul>
     *   <li><b>先检索后流式</b>：检索必须在开始输出前完成，否则无法组装上下文；</li>
     *   <li><b>拒答也走流式</b>：保持前端处理一致（都是同一个 SSE 通道）；</li>
     *   <li><b>引用在最后发</b>：回答生成完才知道哪些引用真正被用到
     *       （模型可能只引用部分资料）。实现上先发完文本，再发一次引用事件。</li>
     * </ul>
     *
     * @param question   问题
     * @param tenantId   租户
     * @param docIds     文档范围
     * @param onDelta    增量回调（文本片段）
     * @param onComplete 完成回调（引用 + 用量）
     */
    public void answerStream(String question, Long tenantId, List<Long> docIds,
                             ChatService.DeltaConsumer onDelta,
                             StreamCompleteConsumer onComplete) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        long start = System.currentTimeMillis();

        float[] queryVector = embeddingService.embed(question);
        HybridRetriever.RetrievalResult retrieval =
                hybridRetriever.retrieve(queryVector, question, tenantId, docIds);

        boolean rejected = retrieval.isEmpty() || Boolean.TRUE.equals(retrieval.getRejected());
        ContextAssembler.AssembledPrompt prompt = rejected
                ? contextAssembler.assembleReject(question, "检索相关度不足")
                : contextAssembler.assemble(question, retrieval.getHits());

        chatService.streamChat(toMessages(prompt), onDelta, resp -> {
            List<QaAnswer.Reference> refs = rejected
                    ? List.of()
                    : buildReferences(prompt.getUsedHits());
            StreamResult result = new StreamResult();
            result.setRejected(rejected);
            result.setRejectReason(rejected ? "检索相关度低于阈值" : null);
            result.setReferences(refs);
            result.setPromptTokens(resp.getPromptTokens());
            result.setCompletionTokens(resp.getCompletionTokens());
            result.setLatencyMs(System.currentTimeMillis() - start);
            result.setModel(chatService.modelName());
            result.setRetrieval(retrieval);
            onComplete.accept(result);
        });
    }

    /**
     * 把组装好的提示词转成消息列表
     */
    private List<ChatService.ChatMessage> toMessages(ContextAssembler.AssembledPrompt prompt) {
        List<ChatService.ChatMessage> messages = new ArrayList<>(2);
        messages.add(ChatService.ChatMessage.system(prompt.getSystemPrompt()));
        messages.add(ChatService.ChatMessage.user(prompt.getUserPrompt()));
        return messages;
    }

    /**
     * 构造引用列表：把提示词里的 [1][2]... 映射回 chunk 详情
     */
    private List<QaAnswer.Reference> buildReferences(List<HybridRetriever.FusedHit> usedHits) {
        List<QaAnswer.Reference> refs = new ArrayList<>();
        if (usedHits == null) {
            return refs;
        }
        for (int i = 0; i < usedHits.size(); i++) {
            HybridRetriever.FusedHit hit = usedHits.get(i);
            QaAnswer.Reference ref = new QaAnswer.Reference();
            // 编号从 1 开始，与提示词里的 [n] 对应
            ref.setIndex(i + 1);
            ref.setChunkId(hit.getChunkId());
            ref.setDocId(hit.getDocId());
            ref.setChunkIndex(hit.getChunkIndex());
            ref.setScore(hit.getFinalScore());
            // 引用摘要：取前 80 字，便于前端展示「来自哪一段」
            String content = hit.getContent() == null ? "" : hit.getContent();
            ref.setSnippet(content.length() > 80 ? content.substring(0, 80) + "..." : content);
            refs.add(ref);
        }
        return refs;
    }

    private String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 30 ? s : s.substring(0, 30) + "...";
    }

    /**
     * 流式完成回调
     */
    @FunctionalInterface
    public interface StreamCompleteConsumer {
        void accept(StreamResult result);
    }

    /**
     * 流式问答结果（在文本流结束后发送）
     */
    @lombok.Data
    public static class StreamResult {
        private Boolean rejected;
        private String rejectReason;
        private List<QaAnswer.Reference> references;
        private Integer promptTokens;
        private Integer completionTokens;
        private Long latencyMs;
        private String model;
        private HybridRetriever.RetrievalResult retrieval;
    }
}
