package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import lombok.extern.slf4j.Slf4j;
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
@Slf4j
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
        // 高危演示工具（W8-P16）：需要人工确认后执行
        register(new DeleteTempDocTool());
    }

    /** 查工具实例（循环层判断是否需要人工确认用） */
    public Tool get(String name) {
        return tools.get(name);
    }

    /**
     * 注册知识库检索工具（W8-P13）
     *
     * <p><b>为什么用 setter 而不是构造器参数</b>：{@code QaService} 依赖向量库、
     * embedding、rerank 一整条链路，构造期注入会让 {@code ToolRegistry} 变成重型 bean；
     * 且单测里 {@code ToolRegistry(null, mapper)} 也要能构造（不需要 QaService）。
     * 用 setter 让「有 QaService 就注册这个工具，没有就跳过」。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQaService(com.buildcloud.ai.service.qa.QaService qaService) {
        if (qaService != null) {
            register(new KnowledgeSearchTool(qaService, 1L));
            log.info("[ToolRegistry][已注册知识库检索工具]");
        }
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
