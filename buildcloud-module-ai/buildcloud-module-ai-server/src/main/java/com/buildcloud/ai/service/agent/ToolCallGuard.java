package com.buildcloud.ai.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 工具调用保护（W8-P16，P1）
 *
 * <h3>解决什么问题</h3>
 * <p>模型（尤其是小模型）在 Agent 循环里会犯两类病：</p>
 * <ol>
 *   <li><b>死磕同一个工具</b>：查不到结果就反复调同一个工具同一套参数，直到耗尽轮次；</li>
 *   <li><b>无节制调工具</b>：一轮里塞十几个 tool_calls，token 和延迟都失控。</li>
 * </ol>
 *
 * <h3>三层防线</h3>
 * <table border="1">
 *   <tr><th>防线</th><th>阈值</th><th>命中后</th></tr>
 *   <tr><td>轮次上限</td><td>5（AgentLoopService 已有）</td><td>结束循环</td></tr>
 *   <tr><td>单工具上限</td><td><b>3 次</b></td><td>拒绝该次调用，回传错误给模型</td></tr>
 *   <tr><td>总调用上限</td><td><b>10 次</b></td><td>拒绝该次调用</td></tr>
 *   <tr><td>重复调用（同工具同参数）</td><td><b>1 次</b></td><td>拒绝，提示「已调用过且结果相同」</td></tr>
 * </table>
 *
 * <h3>为什么拒绝而不是抛异常</h3>
 * <p>抛异常会中断整个循环，用户拿不到任何答案。拒绝则把错误**作为工具结果回传给模型**，
 * 模型看到「你已经调过这个工具了」通常会在下一轮换个策略——这是 OpenAI 协议推荐的
 * 错误反馈方式（tool message 里放错误信息）。</p>
 *
 * @author buildcloud
 */
@Slf4j
public class ToolCallGuard {

    /** 单个工具最大调用次数 */
    private static final int MAX_CALLS_PER_TOOL = 3;
    /** 总调用次数上限 */
    private static final int MAX_TOTAL_CALLS = 10;

    private final ObjectMapper objectMapper;

    /** 每个工具被调用的次数 */
    private final Map<String, Integer> perToolCount = new HashMap<>();
    /** 已执行过的调用签名（工具名 + 规范化参数） */
    private final Set<String> executedSignatures = new HashSet<>();
    /** 总调用次数 */
    private int totalCalls = 0;

    /** 本次被拒绝的调用记录（用于上报与排查） */
    private final List<Rejection> rejections = new ArrayList<>();

    public ToolCallGuard(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 检查是否允许本次调用
     *
     * @param toolName  工具名
     * @param arguments 参数（JSON 字符串）
     * @return null 表示允许；非 null 是拒绝原因（应作为工具结果回传给模型）
     */
    public String checkAndReserve(String toolName, String arguments) {
        // ① 总调用上限
        if (totalCalls >= MAX_TOTAL_CALLS) {
            String reason = String.format(
                    "工具调用总数已达上限（%d 次），请基于已有信息直接回答。", MAX_TOTAL_CALLS);
            record(toolName, arguments, "TOTAL_LIMIT", reason);
            return "【调用被拒绝】" + reason;
        }

        // ② 单工具上限
        int count = perToolCount.getOrDefault(toolName, 0);
        if (count >= MAX_CALLS_PER_TOOL) {
            String reason = String.format(
                    "工具 %s 已被调用 %d 次（上限 %d），请换一种方式或直接基于已有结果回答。",
                    toolName, count, MAX_CALLS_PER_TOOL);
            record(toolName, arguments, "PER_TOOL_LIMIT", reason);
            return "【调用被拒绝】" + reason;
        }

        // ③ 重复调用检测（同工具 + 同参数）
        String signature = signature(toolName, arguments);
        if (executedSignatures.contains(signature)) {
            String reason = String.format(
                    "你已经用相同参数调用过 %s，结果不会变化。请直接使用之前的结果，或换参数/换工具。",
                    toolName);
            record(toolName, arguments, "DUPLICATE", reason);
            return "【调用被拒绝】" + reason;
        }

        // 放行：预占配额
        totalCalls++;
        perToolCount.put(toolName, count + 1);
        executedSignatures.add(signature);
        return null;
    }

    /**
     * 计算调用签名
     *
     * <p><b>为什么要规范化参数</b>：{@code {"a":1,"b":2}} 与 {@code {"b":2,"a":1}}
     * 是同一个调用，但不规范化时字符串不同，重复检测会漏判。</p>
     *
     * <p>做法：把 JSON 对象的字段按 key 排序后重新序列化。</p>
     */
    String signature(String toolName, String arguments) {
        return toolName + "|" + normalizeJson(arguments);
    }

    /**
     * 规范化 JSON：对象字段排序，数组保持顺序
     *
     * @return 规范化后的紧凑 JSON；解析失败返回原始字符串（保守：宁可漏判也不误判）
     */
    String normalizeJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return "{}";
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            return serializeSorted(node);
        } catch (Exception e) {
            // 参数不是合法 JSON：直接返回原文，让 checkAndReserve 正常走后面的逻辑
            // （真正执行时 isLegalJson 检查会拦下来）
            return raw.trim();
        }
    }

    private String serializeSorted(JsonNode node) {
        if (node.isObject()) {
            // TreeMap 保证 key 有序
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.fieldNames().forEachRemaining(f -> sorted.put(f, node.get(f)));
            ObjectNode rebuilt = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> e : sorted.entrySet()) {
                rebuilt.set(e.getKey(), rebuild(e.getValue()));
            }
            return rebuilt.toString();
        }
        return node.toString();
    }

    private JsonNode rebuild(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.fieldNames().forEachRemaining(f -> sorted.put(f, node.get(f)));
            ObjectNode rebuilt = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> e : sorted.entrySet()) {
                rebuilt.set(e.getKey(), rebuild(e.getValue()));
            }
            return rebuilt;
        }
        if (node.isArray()) {
            var arr = objectMapper.createArrayNode();
            for (JsonNode child : node) {
                arr.add(rebuild(child));
            }
            return arr;
        }
        return node;
    }

    private void record(String toolName, String arguments, String code, String reason) {
        Rejection r = new Rejection();
        r.setToolName(toolName);
        r.setArguments(abbreviate(arguments));
        r.setCode(code);
        r.setReason(reason);
        rejections.add(r);
        log.warn("[guard][拒绝 {}] tool={} reason={}", code, toolName, reason);
    }

    // ============================================================ 对外只读

    public int getTotalCalls() {
        return totalCalls;
    }

    public List<Rejection> getRejections() {
        return rejections;
    }

    /** 统计快照（上报给前端/日志） */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalCalls", totalCalls);
        m.put("maxTotalCalls", MAX_TOTAL_CALLS);
        m.put("perToolCount", new LinkedHashMap<>(perToolCount));
        m.put("maxCallsPerTool", MAX_CALLS_PER_TOOL);
        m.put("rejectionCount", rejections.size());
        m.put("rejections", rejections);
        return m;
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 120 ? s : s.substring(0, 120) + "...");
    }

    /**
     * 被拒绝的调用
     */
    @lombok.Data
    public static class Rejection {
        private String toolName;
        private String arguments;
        /** TOTAL_LIMIT / PER_TOOL_LIMIT / DUPLICATE */
        private String code;
        private String reason;
    }
}
