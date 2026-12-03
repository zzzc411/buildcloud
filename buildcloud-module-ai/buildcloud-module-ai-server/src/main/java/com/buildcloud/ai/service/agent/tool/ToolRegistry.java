package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具注册表（W8-P12）
 *
 * <p>维护「工具名 → 工具实例」的映射，并提供两类能力：</p>
 * <ul>
 *   <li><b>给模型看</b>：{@link #toolDefinitions()} 输出 tools 定义 JSON 列表，
 *       直接塞进 chat 请求的 {@code tools} 字段；</li>
 *   <li><b>执行</b>：{@link #execute(String, JsonNode, ToolContext)} 按名分发。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Component
public class ToolRegistry {

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final ObjectMapper objectMapper;

    public ToolRegistry(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        // 注册第一批只读查询工具
        register(new QueryProjectTool(jdbcTemplate, objectMapper));
        register(new QueryMaterialStockTool(jdbcTemplate, objectMapper));
        register(new QueryRequisitionTool(jdbcTemplate, objectMapper));
    }

    public void register(Tool tool) {
        tools.put(tool.name(), tool);
    }

    /**
     * 输出给模型的 tools 定义（OpenAI function calling 协议）
     *
     * <p>每项形如：{@code {"type":"function","function":{"name":"...","description":"...","parameters":{...}}}}</p>
     */
    public List<String> toolDefinitions() {
        return tools.values().stream()
                .map(t -> {
                    ObjectNode fn = objectMapper.createObjectNode();
                    fn.put("name", t.name());
                    fn.put("description", t.description());
                    try {
                        fn.set("parameters", objectMapper.readTree(t.parametersSchema()));
                    } catch (Exception e) {
                        // schema 是手写的，若解析失败是编码错误，快速暴露
                        throw new IllegalStateException("工具 " + t.name() + " 的 schema 非法", e);
                    }
                    ObjectNode root = objectMapper.createObjectNode();
                    root.put("type", "function");
                    root.set("function", fn);
                    return root.toString();
                })
                .toList();
    }

    /**
     * 按名执行工具
     *
     * @param name      工具名
     * @param arguments 模型传来的参数
     * @param context   工具上下文（含 tenantId）
     * @return 执行结果文本；工具不存在时返回错误文本（不抛异常，让模型能感知并重试）
     */
    public String execute(String name, com.fasterxml.jackson.databind.JsonNode arguments,
                          Tool.ToolContext context) {
        Tool tool = tools.get(name);
        if (tool == null) {
            return "错误：工具 " + name + " 不存在。可用工具：" + tools.keySet();
        }
        return tool.execute(arguments, context);
    }

    /** 是否有叫这个名字的工具（Agent 循环层判空用） */
    public boolean contains(String name) {
        return tools.containsKey(name);
    }
}
