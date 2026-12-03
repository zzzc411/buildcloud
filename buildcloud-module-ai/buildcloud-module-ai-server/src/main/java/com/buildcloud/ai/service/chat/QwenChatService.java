package com.buildcloud.ai.service.chat;

import com.buildcloud.ai.framework.config.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 真实对话模型实现（OpenAI 兼容协议，主用阿里云百炼 qwen-flash，备 DeepSeek）
 *
 * <h3>为什么同一个实现能对接多家</h3>
 * <p>DeepSeek、阿里云百炼、Moonshot 等都遵循 **OpenAI 兼容协议**（{@code /chat/completions}），
 * 差异只在 {@code base-url}、{@code model}、{@code api-key}。所以「多供应商切换」在代码层
 * 不需要多套实现——这正是 D19 要求「统一走 OpenAI 兼容协议」的价值。</p>
 *
 * <h3>流式的实现要点</h3>
 * <ol>
 *   <li><b>SSE 解析</b>：响应是 {@code text/event-stream}，每行 {@code data: {...}}，
 *       以 {@code data: [DONE]} 结束；</li>
 *   <li><b>usage 在最后一帧</b>：OpenAI 协议要求 {@code stream_options.include_usage=true}
 *       才会在流末尾返回 usage，**不加就拿不到 token 数**（成本核算就废了）；</li>
 *   <li><b>边读边回调</b>：不能先读完再回调，那样就失去流式的意义；</li>
 *   <li><b>客户端断开要中止</b>：回调抛异常时立即停止读取并关闭连接，否则模型继续生成白烧 token。</li>
 * </ol>
 *
 * <h3>成本控制（本项目预算 ¥50/免费额度）</h3>
 * <ul>
 *   <li>{@code max_tokens} 限制单次生成上限；</li>
 *   <li>usage 每次回填，供上层统计与熔断；</li>
 *   <li>重试次数可配（默认 2），避免网络抖动时无意义重试烧钱。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "buildcloud.ai.chat", name = "provider",
        havingValue = "qwen", matchIfMissing = false)
public class QwenChatService implements ChatService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final AiProperties.Chat properties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public QwenChatService(AiProperties aiProperties, ObjectMapper objectMapper) {
        this.properties = aiProperties.getChat();
        this.objectMapper = objectMapper;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(properties.getTimeoutSeconds(), TimeUnit.SECONDS)
                .writeTimeout(Duration.ofSeconds(30))
                // 流式响应可能持续很久，读超时设大一些（配置项控制）
                .build();
        log.info("[QwenChatService][已启用] model={} baseUrl={} apiKeyConfigured={}",
                properties.getModel(), properties.getBaseUrl(),
                properties.getApiKey() != null && !properties.getApiKey().isBlank());
    }

    @Override
    public ChatResponse chat(List<ChatMessage> messages) {
        requireApiKey();
        String url = trimTrailingSlash(properties.getBaseUrl()) + "/chat/completions";
        ObjectNode payload = buildPayload(messages, false);

        Request request = new Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer " + properties.getApiKey())
                .addHeader("Content-Type", "application/json")
                .post(RequestBody.create(payload.toString(), JSON))
                .build();

        long start = System.currentTimeMillis();
        try (Response response = httpClient.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("chat 调用失败 http=" + response.code()
                        + " body=" + truncate(body, 800));
            }
            JsonNode root = objectMapper.readTree(body);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("chat 响应缺少 choices: " + truncate(body, 500));
            }
            ChatResponse result = new ChatResponse();
            result.setContent(choices.get(0).path("message").path("content").asText(""));
            fillUsage(result, root);
            result.setLatencyMs(System.currentTimeMillis() - start);
            result.setModel(root.path("model").asText(properties.getModel()));
            log.info("[chat][完成] model={} prompt={} completion={} elapsed={}ms",
                    result.getModel(), result.getPromptTokens(), result.getCompletionTokens(),
                    result.getLatencyMs());
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("chat 网络异常: " + e.getMessage(), e);
        }
    }

    @Override
    public void streamChat(List<ChatMessage> messages, DeltaConsumer onDelta, CompleteConsumer onComplete) {
        requireApiKey();
        String url = trimTrailingSlash(properties.getBaseUrl()) + "/chat/completions";
        ObjectNode payload = buildPayload(messages, true);

        Request request = new Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer " + properties.getApiKey())
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream")
                .post(RequestBody.create(payload.toString(), JSON))
                .build();

        long start = System.currentTimeMillis();
        StringBuilder fullContent = new StringBuilder();
        Integer promptTokens = null;
        Integer completionTokens = null;
        String modelName = properties.getModel();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String err = response.body() == null ? "" : response.body().string();
                throw new IllegalStateException("chat 流式调用失败 http=" + response.code()
                        + " body=" + truncate(err, 800));
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IllegalStateException("chat 流式响应为空");
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) {
                        continue;
                    }
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    JsonNode chunk = objectMapper.readTree(data);
                    if (chunk.has("model")) {
                        modelName = chunk.get("model").asText(modelName);
                    }
                    // 部分实现会在每个 chunk 带 usage（最后一个非 null），有的只在末帧带
                    if (chunk.has("usage") && !chunk.get("usage").isNull()) {
                        JsonNode usage = chunk.get("usage");
                        promptTokens = usage.path("prompt_tokens").asInt(0);
                        completionTokens = usage.path("completion_tokens").asInt(0);
                    }
                    JsonNode delta = chunk.path("choices").path(0).path("delta");
                    String content = delta.path("content").asText("");
                    if (!content.isEmpty()) {
                        fullContent.append(content);
                        // 回调抛异常（如客户端断开）→ 直接跳出并关闭连接，停止烧 token
                        onDelta.accept(content);
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("chat 流式网络异常: " + e.getMessage(), e);
        }

        ChatResponse result = new ChatResponse();
        result.setContent(fullContent.toString());
        // 流式可能拿不到 usage（服务端未返回）→ 用字符估算兜底，但打日志标明是估算值
        if (promptTokens == null) {
            log.warn("[streamChat][服务端未返回 usage，使用估算值（成本统计不精确）]");
            promptTokens = estimateTokens(messages);
        }
        if (completionTokens == null) {
            completionTokens = (int) Math.ceil(fullContent.length() * 0.8);
        }
        result.setPromptTokens(promptTokens);
        result.setCompletionTokens(completionTokens);
        result.setLatencyMs(System.currentTimeMillis() - start);
        result.setModel(modelName);
        log.info("[streamChat][完成] model={} chars={} prompt={} completion={} elapsed={}ms",
                modelName, fullContent.length(), promptTokens, completionTokens, result.getLatencyMs());
        onComplete.accept(result);
    }

    /**
     * 构造请求体
     *
     * @param stream 是否流式
     */
    private ObjectNode buildPayload(List<ChatMessage> messages, boolean stream) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", properties.getModel());
        ArrayNode array = payload.putArray("messages");
        for (ChatMessage m : messages) {
            ObjectNode node = array.addObject();
            node.put("role", m.getRole());
            node.put("content", m.getContent());
            // tool 角色必须带 tool_call_id（OpenAI 协议要求，否则模型报错）
            if ("tool".equals(m.getRole())) {
                if (m.getToolCallId() != null) {
                    node.put("tool_call_id", m.getToolCallId());
                }
                if (m.getName() != null) {
                    node.put("name", m.getName());
                }
            }
            // assistant 消息若带 tool_calls，必须序列化回去（否则模型失忆）
            if ("assistant".equals(m.getRole()) && m.getToolCalls() != null
                    && !m.getToolCalls().isEmpty()) {
                ArrayNode calls = node.putArray("tool_calls");
                for (ToolCall tc : m.getToolCalls()) {
                    ObjectNode call = calls.addObject();
                    call.put("id", tc.getId());
                    call.put("type", "function");
                    ObjectNode fn = call.putObject("function");
                    fn.put("name", tc.getName());
                    fn.put("arguments", tc.getArguments());
                }
            }
        }
        if (properties.getTemperature() != null) {
            payload.put("temperature", properties.getTemperature());
        }
        if (properties.getMaxTokens() != null) {
            payload.put("max_tokens", properties.getMaxTokens());
        }
        payload.put("stream", stream);
        if (stream) {
            // 关键：不开启这个，流式响应末尾不会有 usage，成本统计就是瞎猜
            ObjectNode streamOptions = payload.putObject("stream_options");
            streamOptions.put("include_usage", true);
        }
        return payload;
    }

    private void fillUsage(ChatResponse response, JsonNode root) {
        JsonNode usage = root.get("usage");
        if (usage != null && !usage.isNull()) {
            response.setPromptTokens(usage.path("prompt_tokens").asInt(0));
            response.setCompletionTokens(usage.path("completion_tokens").asInt(0));
        } else {
            response.setPromptTokens(0);
            response.setCompletionTokens(0);
        }
    }

    private void requireApiKey() {
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    "未配置 DASHSCOPE_API_KEY。请在 docker/.env 或环境变量中注入；"
                            + "本地管道验证可设 buildcloud.ai.chat.provider=mock");
        }
    }

    private int estimateTokens(List<ChatMessage> messages) {
        int chars = messages.stream()
                .mapToInt(m -> m.getContent() == null ? 0 : m.getContent().length()).sum();
        return (int) Math.ceil(chars * 1.2);
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    @Override
    public String modelName() {
        return properties.getModel();
    }

    /**
     * 带工具的非流式对话
     *
     * <p>在现有 {@link #chat} 基础上，请求体加 {@code tools} 字段，响应解析 {@code tool_calls}。
     * 复用了同一套 OkHttp + 错误处理，只多了 tools 的组装与 tool_calls 的解析。</p>
     */
    @Override
    public ToolChatResponse chatWithTools(List<ChatMessage> messages, List<String> tools) {
        requireApiKey();
        String url = trimTrailingSlash(properties.getBaseUrl()) + "/chat/completions";
        ObjectNode payload = buildPayload(messages, false);

        // 追加 tools 定义（OpenAI function calling 协议）
        if (tools != null && !tools.isEmpty()) {
            ArrayNode toolsArray = payload.putArray("tools");
            for (String toolJson : tools) {
                JsonNode toolNode;
                try {
                    toolNode = objectMapper.readTree(toolJson);
                } catch (Exception e) {
                    throw new IllegalStateException("工具定义 JSON 非法: " + toolJson, e);
                }
                toolsArray.add(toolNode);
            }
        }

        Request request = new Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer " + properties.getApiKey())
                .addHeader("Content-Type", "application/json")
                .post(RequestBody.create(payload.toString(), JSON))
                .build();

        long start = System.currentTimeMillis();
        try (Response response = httpClient.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("chat 调用失败 http=" + response.code()
                        + " body=" + truncate(body, 800));
            }
            JsonNode root = objectMapper.readTree(body);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("chat 响应缺少 choices: " + truncate(body, 500));
            }
            JsonNode message = choices.get(0).path("message");

            ToolChatResponse result = new ToolChatResponse();
            result.setContent(message.path("content").asText(""));

            // 解析 tool_calls
            JsonNode toolCallsNode = message.path("tool_calls");
            if (toolCallsNode != null && toolCallsNode.isArray() && toolCallsNode.size() > 0) {
                List<ToolCall> toolCalls = new java.util.ArrayList<>();
                for (JsonNode tc : toolCallsNode) {
                    ToolCall call = new ToolCall();
                    call.setId(tc.path("id").asText(""));
                    call.setName(tc.path("function").path("name").asText(""));
                    call.setArguments(tc.path("function").path("arguments").asText(""));
                    toolCalls.add(call);
                }
                result.setToolCalls(toolCalls);
            }

            result.setPromptTokens(root.path("usage").path("prompt_tokens").asInt(0));
            result.setCompletionTokens(root.path("usage").path("completion_tokens").asInt(0));
            result.setLatencyMs(System.currentTimeMillis() - start);
            result.setModel(root.path("model").asText(properties.getModel()));

            log.info("[chatWithTools][完成] model={} tools={} toolCalls={} prompt={} completion={}",
                    result.getModel(), tools == null ? 0 : tools.size(),
                    result.getToolCalls() == null ? 0 : result.getToolCalls().size(),
                    result.getPromptTokens(), result.getCompletionTokens());
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("chat 网络异常: " + e.getMessage(), e);
        }
    }
}
