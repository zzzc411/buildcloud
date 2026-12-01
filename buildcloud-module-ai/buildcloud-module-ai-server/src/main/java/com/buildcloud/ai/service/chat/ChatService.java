package com.buildcloud.ai.service.chat;

import java.util.List;

/**
 * 对话模型服务（LLM）
 *
 * <h3>为什么同时提供「流式」和「非流式」两个方法</h3>
 * <ul>
 *   <li><b>流式</b>（{@link #streamChat}）：面向用户的问答必须流式——LLM 生成 500 字要十几秒，
 *       非流式会让用户盯着空白页等；流式能边生成边显示，体验差异巨大。</li>
 *   <li><b>非流式</b>（{@link #chat}）：评测集要批量跑 20 条并做自动打分，
 *       流式反而增加复杂度；另外「问题改写」这类内部调用也不需要流式。</li>
 * </ul>
 *
 * <h3>Token 用量</h3>
 * <p>每次调用都要回填 usage（prompt/completion tokens），这是成本核算的唯一数据源。
 * 流式响应的 usage 通常在**最后一个 chunk** 里返回（OpenAI 协议要求
 * {@code stream_options.include_usage=true}），漏了它就没法算成本。</p>
 *
 * @author buildcloud
 */
public interface ChatService {

    /**
     * 非流式对话
     *
     * @param messages 消息列表（system/user/assistant 按顺序）
     * @return 完整回复 + 用量
     */
    ChatResponse chat(List<ChatMessage> messages);

    /**
     * 流式对话
     *
     * <p>实现方每产出一段文本就回调 {@code onDelta}；结束时回调一次 {@code onComplete}
     * （带完整文本与用量）。**回调抛出的异常应向调用方传播**——比如客户端断开连接，
     * 应该中止后续调用以省 token。</p>
     *
     * @param messages   消息列表
     * @param onDelta    增量回调（每个 token/片段触发一次）
     * @param onComplete 完成回调（完整文本 + 用量）
     */
    void streamChat(List<ChatMessage> messages, DeltaConsumer onDelta, CompleteConsumer onComplete);

    /**
     * 当前模型名（写入消息表，便于换模型后对比质量）
     */
    String modelName();

    /**
     * 增量回调
     */
    @FunctionalInterface
    interface DeltaConsumer {
        void accept(String delta);
    }

    /**
     * 完成回调
     */
    @FunctionalInterface
    interface CompleteConsumer {
        void accept(ChatResponse response);
    }

    /**
     * 消息
     */
    @lombok.Data
    @lombok.AllArgsConstructor
    class ChatMessage {
        /** 角色：system / user / assistant */
        private String role;
        private String content;

        public static ChatMessage system(String content) {
            return new ChatMessage("system", content);
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content);
        }

        public static ChatMessage assistant(String content) {
            return new ChatMessage("assistant", content);
        }

        public String getRole() {
            return role;
        }

        public String getContent() {
            return content;
        }
    }

    /**
     * 对话响应
     */
    @lombok.Data
    class ChatResponse {
        /** 完整回复文本（流式时由各 delta 拼接而成） */
        private String content;
        /** 提示词 token 数 */
        private Integer promptTokens;
        /** 生成 token 数 */
        private Integer completionTokens;
        /** 端到端耗时 */
        private Long latencyMs;
        /** 模型名 */
        private String model;

        public int totalTokens() {
            return (promptTokens == null ? 0 : promptTokens)
                    + (completionTokens == null ? 0 : completionTokens);
        }
    }
}
