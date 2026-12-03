package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 库存查询工具（W8-P12）
 *
 * <p>查询 {@code bc_material_stock} 表。这是本项目性能主战场的核心数据，
 * 也是「AI 查结构化数据」最有说服力的演示——问「还有多少库存」直接查库返回真实数字。</p>
 *
 * <p><b>projectId 是必填</b>：库存按项目维度存在，缺了它查询无意义。</p>
 *
 * @author buildcloud
 */
public class QueryMaterialStockTool implements Tool {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public QueryMaterialStockTool(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "query_material_stock";
    }

    @Override
    public String description() {
        return "查询项目库存：返回某项目下物料的可用数量（available_qty）和锁定数量（locked_qty）。\n"
                + "【何时使用】用户提到「库存」「还剩多少」「有没有货」「锁定多少」时**立即调用本工具**。\n"
                + "【重要】只要问题里出现了项目ID数字（如「项目 8001」「8001 项目」），"
                + "就直接把该数字作为 projectId 调用本工具，**不要先去查项目是否存在**。\n"
                + "【参数】projectId 必填；materialId 可选（不传则返回该项目全部物料库存）。\n"
                + "【不要】用本工具查项目基本信息（那是 query_project 的职责）。";
    }

    @Override
    public String parametersSchema() {
        return "{"
                + "\"type\":\"object\","
                + "\"properties\":{"
                + "\"projectId\":{\"type\":\"integer\",\"description\":\"项目ID，必填\"},"
                + "\"materialId\":{\"type\":\"integer\",\"description\":\"物料ID，可空（不传返回该项目全部）\"}"
                + "},"
                + "\"required\":[\"projectId\"]"
                + "}";
    }

    @Override
    public String execute(JsonNode arguments, ToolContext context) {
        if (!arguments.hasNonNull("projectId")) {
            // 参数缺失：返回明确错误，让模型修正参数重试（循环层会处理）
            return "错误：缺少必填参数 projectId。请先确认用户说的是哪个项目。";
        }
        long projectId = arguments.get("projectId").asLong();
        Long materialId = arguments.hasNonNull("materialId")
                ? arguments.get("materialId").asLong() : null;

        StringBuilder sql = new StringBuilder(
                "SELECT project_id, material_id, available_qty, locked_qty FROM bc_material_stock "
                        + "WHERE deleted = 0 AND tenant_id = ? AND project_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(context.getTenantId() == null ? 0L : context.getTenantId());
        args.add(projectId);

        if (materialId != null) {
            sql.append(" AND material_id = ?");
            args.add(materialId);
        }
        sql.append(" ORDER BY material_id ASC LIMIT 20");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), args.toArray());

        if (rows.isEmpty()) {
            return "项目 #" + projectId + (materialId != null ? " 物料 #" + materialId : "")
                    + " 没有库存记录（可能从未入库）。";
        }

        StringBuilder sb = new StringBuilder("项目 #").append(projectId)
                .append(" 的库存：\n");
        for (Map<String, Object> row : rows) {
            sb.append("- 物料#").append(row.get("material_id"))
                    .append("：可用 ").append(nvl(row.get("available_qty")))
                    .append("，锁定 ").append(nvl(row.get("locked_qty"))).append("\n");
        }
        return sb.toString();
    }

    private String nvl(Object o) {
        return o == null ? "0" : o.toString();
    }
}
