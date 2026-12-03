package com.buildcloud.ai.service.memory;

import com.buildcloud.ai.service.chat.ChatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 上下文压缩器（W8-P12，P4）
 *
 * <h3>要解决的问题</h3>
 * <p>长对话会累积大量历史消息，最终超出模型上下文窗口 → 请求被拒或回答质量骤降。
 * 本类在**接近阈值前**把早期对话压缩成摘要，让长任务能继续跑。</p>
 *
 * <h3>三级降级策略（这是核心设计）</h3>
 * <table border="1">
 *   <tr><th>级别</th><th>手段</th><th>代价</th><th>何时用</th></tr>
 *   <tr><td>L0</td><td>不动</td><td>0</td><td>token &lt; 70% 阈值</td></tr>
 *   <tr><td>L1</td><td>**LLM 摘要**早期对话</td><td>~200 token 一次</td><td>超过阈值，且有足够历史可摘</td></tr>
 *   <tr><td>L2</td><td>**硬裁剪**最旧消息</td><td>丢信息</td><td>L1 失败（LLM 不可用）或仍超阈值</td></tr>
 * </table>
 *
 * <p><b>为什么必须有 L2</b>：如果 L1 的 LLM 调用失败，没有降级就会直接冲向模型上限报错。
 * 硬裁剪虽然丢信息，但至少保证请求能发出去——「能继续跑」优先于「信息完整」。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class ContextCompressor {

    /**
     * 触发压缩的阈值比例（相对模型上下文窗口）
     *
     * <p>为什么是 70% 而不是 90%：留出空间给 ① 本次生成的回答
     * ② 工具调用往返 ③ 估算误差。压得太晚就直接超限了。</p>
     */
    private static final double TRIGGER_RATIO = 0.70;

    /**
     * 模型上下文窗口（qwen-flash 约 131k，这里保守取 30k）
     *
     * <p>为什么不用真实的 131k：本项目单次问答实际只需 2-6k token，
     * 用 30k 作为预算能更早触发压缩，避免「等到真的爆了才处理」。
     * 这个值应可配置（见 AiProperties），这里给出保守默认。</p>
     */
    private static final int DEFAULT_CONTEXT_BUDGET = 30000;

    /** 摘要时至少保留的最近轮数（摘要太激进会丢上下文连贯性） */
    private static final int KEEP_RECENT_TURNS = 3;

    /** 摘要结果的最大字数（防止摘要本身太长） */
    private static final int MAX_SUMMARY_CHARS = 400;

    private final ChatService chatService;

    public ContextCompressor(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 压缩结果
     */
    public static class CompressResult {
        /** 压缩后的消息列表 */
        public List<ChatService.ChatMessage> messages;
        /** 是否发生了压缩 */
        public boolean compressed;
        /** 用了哪一级：none / llm-summary / hard-trim */
        public String level;
        /** 压缩前估算 token */
        public int beforeTokens;
        /** 压缩后估算 token */
        public int afterTokens;
        /** 摘要文本（level=llm-summary 时有值） */
        public String summary;
    }

    /**
     * 按需压缩消息列表
     *
     * @param messages 待发送的完整消息（含 system）
     * @return 压缩结果
     */
    public CompressResult compress(List<ChatService.ChatMessage> messages) {
        CompressResult result = new CompressResult();
        result.messages = messages;
        result.compressed = false;
        result.level = "none";
        result.beforeTokens = estimateTokens(messages);
        result.afterTokens = result.beforeTokens;

        int threshold = (int) (DEFAULT_CONTEXT_BUDGET * TRIGGER_RATIO);
        if (result.beforeTokens <= threshold) {
            return result;   // L0：不需要压缩
        }

        log.info("[compress][触发压缩 before={}阈值={}]", result.beforeTokens, threshold);

        // ---------- L1：LLM 摘要 ----------
        List<ChatService.ChatMessage> summarized = tryLlmSummary(messages, result);
        if (summarized != null) {
            result.messages = summarized;
            result.afterTokens = estimateTokens(summarized);
            result.compressed = true;
            result.level = "llm-summary";
            log.info("[compress][L1 摘要完成 after={} summary={}字]",
                    result.afterTokens, result.summary == null ? 0 : result.summary.length());
            // 摘要后仍超阈值 → 继续降级
            if (result.afterTokens <= threshold) {
                return result;
            }
        }

        // ---------- L2：硬裁剪最旧消息 ----------
        List<ChatService.ChatMessage> trimmed = hardTrim(result.messages, threshold);
        result.messages = trimmed;
        result.afterTokens = estimateTokens(trimmed);
        result.compressed = true;
        result.level = result.summary == null ? "hard-trim"
                : (result.afterTokens < result.beforeTokens ? "llm-summary+trim" : "hard-trim");
        log.info("[compress][L2 硬裁剪 after={} level={}]", result.afterTokens, result.level);

        // ---------- L3：最终兜底——单条消息本身过大就直接截断 ----------
        // 场景：用户粘贴了几万字合同、或工具返回了超大结果。
        // 这种时候删消息没用（system 和当前问题都不能删），只能截断内容。
        if (result.afterTokens > threshold) {
            result.messages = truncateOversized(result.messages, threshold);
            result.afterTokens = estimateTokens(result.messages);
            result.level = result.level + "+truncate";
            log.warn("[compress][L3 截断超长消息 after={} 仍可能超阈值 {}]",
                    result.afterTokens, threshold);
        }
        return result;
    }

    /**
     * L3：截断超长消息内容
     *
     * <p>为什么需要这一级：hardTrim 只能删「中间的历史消息」，
     * 但 system 和当前用户问题必须保留。如果用户粘了 10 万字，删历史救不了，
     * 只能把这单条消息的内容截断。</p>
     *
     * <p>截断策略：按比例分配预算，超长的消息截到剩余预算的份额，并明确标注已被截断
     * （让模型知道信息不完整，而不是误以为看全了）。</p>
     */
    private List<ChatService.ChatMessage> truncateOversized(List<ChatService.ChatMessage> messages,
                                                            int threshold) {
        List<ChatService.ChatMessage> result = new ArrayList<>(messages.size());
        // 每条消息的可用字符预算（token / 1.2，均分给所有消息）
        int perMsgCharBudget = Math.max(200, (int) ((threshold / 1.2) / Math.max(1, messages.size())));
        for (ChatService.ChatMessage m : messages) {
            String content = m.getContent() == null ? "" : m.getContent();
            if (content.length() > perMsgCharBudget) {
                String truncated = content.substring(0, perMsgCharBudget)
                        + "\n…（内容过长已截断，原文 " + content.length() + " 字）";
                // 用 setter 复制，而不是 new ChatMessage(role, content)——
                // 后者会丢掉 tool_call_id / toolCalls 字段，破坏 function calling 协议
                m.setContent(truncated);
                result.add(m);
            } else {
                result.add(m);
            }
        }
        return result;
    }

    /**
     * L1：用 LLM 把早期对话摘要成几句话
     *
     * @return 压缩后的消息；失败返回 null（调用方降级到 L2）
     */
    private List<ChatService.ChatMessage> tryLlmSummary(List<ChatService.ChatMessage> messages,
                                                        CompressResult result) {
        // 分离：system / 早期消息（待摘要） / 最近消息（保留原文）
        ChatService.ChatMessage systemMsg = null;
        List<ChatService.ChatMessage> rest = new ArrayList<>();
        for (ChatService.ChatMessage m : messages) {
            if ("system".equals(m.getRole()) && systemMsg == null) {
                systemMsg = m;
            } else {
                rest.add(m);
            }
        }

        // 保留最近 KEEP_RECENT_TURNS 轮（每轮 2 条），其余送去摘要
        int keepCount = Math.min(rest.size(), KEEP_RECENT_TURNS * 2);
        int splitAt = rest.size() - keepCount;
        if (splitAt <= 1) {
            // 历史太短，摘要没意义 → 交给 L2
            return null;
        }
        List<ChatService.ChatMessage> toSummarize = rest.subList(0, splitAt);
        List<ChatService.ChatMessage> toKeep = rest.subList(splitAt, rest.size());

        String summary = summarize(toSummarize);
        if (summary == null || summary.isBlank()) {
            return null;   // LLM 不可用 → 降级
        }
        result.summary = summary;

        // 重组：system + 摘要（作为 system 的补充）+ 保留的最近消息
        List<ChatService.ChatMessage> rebuilt = new ArrayList<>();
        if (systemMsg != null) {
            rebuilt.add(systemMsg);
        }
        rebuilt.add(ChatService.ChatMessage.system(
                "[更早对话的摘要]\n" + summary + "\n（以上为压缩后的历史，细节可能丢失）"));
        rebuilt.addAll(toKeep);
        return rebuilt;
    }

    /**
     * 调 LLM 生成摘要
     *
     * @return 摘要文本；失败返回 null
     */
    private String summarize(List<ChatService.ChatMessage> toSummarize) {
        try {
            StringBuilder dialog = new StringBuilder();
            for (ChatService.ChatMessage m : toSummarize) {
                String role = "user".equals(m.getRole()) ? "用户" : "助手";
                dialog.append(role).append("：").append(m.getContent()).append("\n");
            }

            String prompt = "把下面这段对话压缩成不超过 " + MAX_SUMMARY_CHARS + " 字的摘要。\n"
                    + "要求：\n"
                    + "1. 保留：用户提出的具体问题、得到的关键结论/数据、用户的偏好与约束\n"
                    + "2. 丢弃：寒暄、重复内容、模型的客套话\n"
                    + "3. 用第三人称陈述，不要写「用户问」「助手答」这类流水账\n"
                    + "4. 只输出摘要正文，不要任何前缀\n\n"
                    + "对话：\n" + dialog;

            ChatService.ChatResponse resp = chatService.chat(List.of(
                    ChatService.ChatMessage.system("你是对话摘要器，只输出摘要正文。"),
                    ChatService.ChatMessage.user(prompt)));

            String content = resp.getContent() == null ? "" : resp.getContent().trim();
            if (content.isEmpty()) {
                return null;
            }
            return content.length() > MAX_SUMMARY_CHARS * 2
                    ? content.substring(0, MAX_SUMMARY_CHARS * 2) : content;
        } catch (Exception e) {
            log.warn("[summarize][LLM 摘要失败，将降级为硬裁剪]", e);
            return null;
        }
    }

    /**
     * L2：硬裁剪——从最旧的开始丢，直到低于阈值
     *
     * <p>保留规则：system 必须留（否则模型失去角色设定），最近的 user 问题必须留
     * （否则模型不知道要回答什么）。只裁中间的对话历史。</p>
     */
    private List<ChatService.ChatMessage> hardTrim(List<ChatService.ChatMessage> messages, int threshold) {
        List<ChatService.ChatMessage> result = new ArrayList<>(messages);
        int guard = 0;
        while (estimateTokens(result) > threshold && result.size() > 3 && guard++ < 200) {
            // 找第一条可裁的消息：跳过 system，且不能是最后一条（当前问题）
            int removeAt = -1;
            for (int i = 0; i < result.size() - 1; i++) {
                if (!"system".equals(result.get(i).getRole())) {
                    removeAt = i;
                    break;
                }
            }
            if (removeAt < 0) {
                break;   // 只剩 system 和当前问题，不能再裁
            }
            result.remove(removeAt);
        }
        return result;
    }

    /**
     * 估算 token（中文约 1.2 token/字，与 QwenChatService 的口径保持一致）
     */
    int estimateTokens(List<ChatService.ChatMessage> messages) {
        long chars = 0;
        for (ChatService.ChatMessage m : messages) {
            // 每条消息有约 4 token 的协议开销（role/content 的结构化包装）
            chars += 4;
            if (m.getContent() != null) {
                chars += (long) Math.ceil(m.getContent().length() * 1.2);
            }
        }
        return (int) chars;
    }
}
