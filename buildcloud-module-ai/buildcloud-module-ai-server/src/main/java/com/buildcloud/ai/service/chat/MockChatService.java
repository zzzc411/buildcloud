package com.buildcloud.ai.service.chat;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mock 对话实现（本地开发 / 单测用，**不调外部 API、不花钱**）
 *
 * <h3>它模拟什么，不模拟什么</h3>
 * <p><b>模拟</b>：流式分片输出（每个 delta 是一个短片段，与真实的 token 流一致）、
 * usage 回填、耗时统计、多轮消息拼接。这让 SSE 管道、会话记忆、引用溯源这些
 * 「与 LLM 无关的工程逻辑」能完整验证。</p>
 *
 * <p><b>不模拟</b>：真实语言理解。它的回答是**基于上下文的模板拼装**——从提示词里
 * 提取「参考资料」片段，按问句关键词挑一段回显。所以：</p>
 * <ul>
 *   <li>能用它验证「检索→组装→流式输出→引用」管道是否通畅；</li>
 *   <li><b>不能用它做 Phase 5 的 20 条评测</b>——答对率会是假的（它只是在复述检索结果）。
 *       评测必须用真实 DeepSeek。</li>
 * </ul>
 *
 * <p>这个边界必须写进实验记录，否则评测数字虚高。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "buildcloud.ai.chat", name = "provider",
        havingValue = "mock", matchIfMissing = false)
public class MockChatService implements ChatService {

    /** 流式分片大小（字符）——模拟真实 token 流的粒度 */
    private static final int DELTA_SIZE = 8;

    public MockChatService() {
        log.info("[MockChatService][已启用 mock 对话：仅用于管道验证，"
                + "评测必须切真实模型，否则答对率无意义]");
    }

    @Override
    public ChatResponse chat(List<ChatMessage> messages) {
        long start = System.currentTimeMillis();
        String answer = generateAnswer(messages);
        ChatResponse response = new ChatResponse();
        response.setContent(answer);
        response.setPromptTokens(estimatePromptTokens(messages));
        response.setCompletionTokens(Math.max(1, answer.length() / 2));
        response.setLatencyMs(System.currentTimeMillis() - start);
        response.setModel(modelName());
        return response;
    }

    @Override
    public void streamChat(List<ChatMessage> messages, DeltaConsumer onDelta, CompleteConsumer onComplete) {
        long start = System.currentTimeMillis();
        String answer = generateAnswer(messages);

        // 按固定粒度切片，模拟逐 token 输出
        AtomicInteger emitted = new AtomicInteger(0);
        for (int i = 0; i < answer.length(); i += DELTA_SIZE) {
            String delta = answer.substring(i, Math.min(i + DELTA_SIZE, answer.length()));
            onDelta.accept(delta);
            emitted.addAndGet(delta.length());
        }

        ChatResponse response = new ChatResponse();
        response.setContent(answer);
        response.setPromptTokens(estimatePromptTokens(messages));
        response.setCompletionTokens(Math.max(1, answer.length() / 2));
        response.setLatencyMs(System.currentTimeMillis() - start);
        response.setModel(modelName());
        log.debug("[streamChat][mock 完成] chars={} elapsed={}ms",
                emitted.get(), response.getLatencyMs());
        onComplete.accept(response);
    }

    /**
     * 生成「回答」：从提示词里提取参考资料，挑与问题最相关的一段复述
     *
     * <p>刻意保持简单——它是管道测试的桩，不是语言模型。</p>
     */
    private String generateAnswer(List<ChatMessage> messages) {
        String systemPrompt = messages.stream()
                .filter(m -> "system".equals(m.getRole()))
                .map(ChatMessage::getContent)
                .findFirst().orElse("");
        String userQuestion = messages.stream()
                .filter(m -> "user".equals(m.getRole()))
                .map(ChatMessage::getContent)
                .reduce((a, b) -> b)   // 取最后一条用户消息（当前问题）
                .orElse("");

        // 拒答场景：提示词里明确告知无相关资料
        if (systemPrompt.contains("没有找到相关资料") || systemPrompt.contains("NO_CONTEXT")) {
            return "根据现有资料无法回答这个问题。建议查阅相关制度文件或咨询业务负责人。";
        }

        String context = extractContext(systemPrompt);
        if (context.isBlank()) {
            return "根据现有资料无法回答这个问题。";
        }

        // 从上下文里挑一段包含问题关键词的句子（模拟「有依据的回答」）
        String bestSentence = pickRelevantSentence(context, userQuestion);
        return "根据知识库中的资料：" + bestSentence
                + "\n\n（本回复由 mock 模型生成，仅用于验证管道；真实回答需接入 DeepSeek。）";
    }

    /**
     * 从系统提示词中提取「参考资料」段落
     */
    private String extractContext(String systemPrompt) {
        int idx = systemPrompt.indexOf("[参考资料");
        if (idx < 0) {
            return systemPrompt;
        }
        return systemPrompt.substring(idx);
    }

    /**
     * 挑出与问题最相关的一句（按 2-gram 重叠度打分）
     */
    private String pickRelevantSentence(String context, String question) {
        String[] sentences = context.split("[。！？\\n]");
        String best = "";
        int bestScore = -1;
        for (String s : sentences) {
            String trimmed = s.trim();
            if (trimmed.length() < 10) {
                continue;
            }
            int score = bigramOverlap(trimmed, question);
            if (score > bestScore) {
                bestScore = score;
                best = trimmed;
            }
        }
        if (best.isBlank()) {
            // 没有明显相关句：返回上下文的第一段（至少有依据）
            String[] fallback = context.split("\\n");
            for (String line : fallback) {
                if (line.trim().length() > 10) {
                    return line.trim();
                }
            }
        }
        return best + "。";
    }

    /**
     * 2-gram 重叠数（简单相关性度量）
     */
    private int bigramOverlap(String a, String b) {
        if (a.length() < 2 || b.length() < 2) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i + 2 <= b.length(); i++) {
            String gram = b.substring(i, i + 2);
            if (a.contains(gram)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 粗略估算提示词 token（中文 1 字 ≈ 1.2 token）
     */
    private int estimatePromptTokens(List<ChatMessage> messages) {
        int chars = messages.stream().mapToInt(m -> m.getContent() == null ? 0 : m.getContent().length()).sum();
        return (int) Math.ceil(chars * 1.2);
    }

    @Override
    public String modelName() {
        return "mock-chat";
    }

    /**
     * 带工具的对话（mock 版）
     *
     * <p>mock 不做真实的工具调用决策——它直接返回普通回答，不发起 tool_calls。
     * 这是为了让 Agent 循环的「无工具」路径能被本地管道测试覆盖；
     * 「有工具」路径必须用真实模型验证（见 AgentLoopService 的集成测试）。</p>
     */
    @Override
    public ToolChatResponse chatWithTools(List<ChatMessage> messages, List<String> tools) {
        ChatResponse plain = chat(messages);
        ToolChatResponse result = new ToolChatResponse();
        result.setContent(plain.getContent());
        result.setToolCalls(java.util.Collections.emptyList());
        result.setPromptTokens(plain.getPromptTokens());
        result.setCompletionTokens(plain.getCompletionTokens());
        result.setLatencyMs(plain.getLatencyMs());
        result.setModel(plain.getModel());
        return result;
    }
}
