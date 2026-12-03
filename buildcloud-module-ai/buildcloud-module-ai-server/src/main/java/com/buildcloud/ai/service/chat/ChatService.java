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
     * 带工具的非流式对话（Agent 用）
     *
     * <p>与 {@link #chat} 的区别：请求会携带 {@code tools} 定义，响应能拿到模型的
     * {@code tool_calls}（模型决定调用哪个工具 + 传什么参数）。执行逻辑由 Agent 循环层负责，
     * 这里只负责「把工具定义发过去、把 tool_calls 拿回来」。</p>
     *
     * @param messages 消息列表（含历史）
     * @param tools    工具定义（JSON 字符串列表，每项是 tools[].function 的 JSON）
     * @return 响应（content 可能为空，此时 toolCalls 非空）
     */
    ToolChatResponse chatWithTools(List<ChatMessage> messages, List<String> tools);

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
        /** 角色：system / user / assistant / tool */
        private String role;
        private String content;
        /** tool 角色专用：对应 assistant 里 tool_calls 的 id */
        private String toolCallId;
        /** tool 角色专用：工具名 */
        private String name;
        /** assistant 角色专用：该消息发起的工具调用（回传历史时必须带上，否则模型失忆） */
        private List<ToolCall> toolCalls;

        public ChatMessage(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public static ChatMessage system(String content) {
            return new ChatMessage("system", content);
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content);
        }

        public static ChatMessage assistant(String content) {
            return new ChatMessage("assistant", content);
        }

        /**
         * assistant 消息 + 工具调用（回传历史用）
         *
         * <p>OpenAI 协议：模型发起 tool_calls 后，历史里这条 assistant 消息必须原样
         * 带着 tool_calls 数组，否则下一轮模型不知道「我上次调用过什么」。</p>
         */
        public static ChatMessage assistantWithToolCalls(String content, List<ToolCall> toolCalls) {
            ChatMessage m = new ChatMessage("assistant", content);
            m.setToolCalls(toolCalls);
            return m;
        }

        /**
         * 工具结果消息（回传给模型，OpenAI 协议 role=tool）
         *
         * @param toolCallId 对应 assistant 消息里 tool_calls[].id
         * @param name       工具名
         * @param content    工具返回结果
         */
        public static ChatMessage tool(String toolCallId, String name, String content) {
            ChatMessage m = new ChatMessage("tool", content);
            m.setToolCallId(toolCallId);
            m.setName(name);
            return m;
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

    /**
     * 带工具的对话响应（Agent 用）
     *
     * <p>模型的响应有两种形态：</p>
     * <ul>
     *   <li><b>最终回答</b>：{@code content} 非空，{@code toolCalls} 为空——循环结束；</li>
     *   <li><b>工具调用请求</b>：{@code content} 为空，{@code toolCalls} 非空——Agent 循环层
     *       需执行工具并把结果回传给模型。</li>
     * </ul>
     */
    @lombok.Data
    class ToolChatResponse {
        /** 回复文本（可能是空的，当模型决定调用工具时） */
        private String content;
        /** 模型请求的工具调用列表（可能为空） */
        private List<ToolCall> toolCalls;
        /** 提示词 token 数 */
        private Integer promptTokens;
        /** 生成 token 数 */
        private Integer completionTokens;
        /** 端到端耗时 */
        private Long latencyMs;
        /** 模型名 */
        private String model;

        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }

        public int totalTokens() {
            return (promptTokens == null ? 0 : promptTokens)
                    + (completionTokens == null ? 0 : completionTokens);
        }
    }

    /**
     * 模型发起的一个工具调用
     */
    @lombok.Data
    class ToolCall {
        /** 工具调用 id（回传给模型时要原样带上） */
        private String id;
        /** 工具名 */
        private String name;
        /** 参数 JSON 字符串（模型生成的，需解析） */
        private String arguments;
    }
}
