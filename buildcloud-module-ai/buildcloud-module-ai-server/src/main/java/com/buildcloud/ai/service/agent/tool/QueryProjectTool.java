package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 项目台账查询工具（W8-P12）
 *
 * <p>查询 {@code bc_project} 表。只读、参数化、强制租户、限制行数。</p>
 *
 * @author buildcloud
 */
public class QueryProjectTool implements Tool {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public QueryProjectTool(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "query_project";
    }

    @Override
    public String description() {
        return "查询项目台账信息。当用户问「有哪些项目」「查某个项目」「项目状态/金额/负责人」时使用。"
                + "可按项目名称、编号、状态过滤。";
    }

    @Override
    public String parametersSchema() {
        // 手写 JSON Schema（比用 Jackson 生成更可控，且不引入额外依赖）
        return "{"
                + "\"type\":\"object\","
                + "\"properties\":{"
                + "\"projectName\":{\"type\":\"string\",\"description\":\"项目名称，模糊匹配，可空\"},"
                + "\"projectNo\":{\"type\":\"string\",\"description\":\"项目编号，精确匹配，可空\"},"
                + "\"status\":{\"type\":\"integer\",\"description\":\"项目状态：0草案 1审批中 2执行中 3已完成 4已终止，可空\"}"
                + "},"
                + "\"required\":[]"
                + "}";
    }

    @Override
    public String execute(JsonNode arguments, ToolContext context) {
        String projectName = text(arguments, "projectName");
        String projectNo = text(arguments, "projectNo");
        Integer status = arguments.hasNonNull("status") ? arguments.get("status").asInt() : null;

        // 参数化查询，绝不拼 SQL 文本
        StringBuilder sql = new StringBuilder(
                "SELECT id, project_no, project_name, project_type, status, contract_amount, "
                        + "manager_user_id, create_time FROM bc_project "
                        + "WHERE deleted = 0 AND tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(context.getTenantId() == null ? 0L : context.getTenantId());

        if (projectName != null && !projectName.isBlank()) {
            sql.append(" AND project_name LIKE ?");
            args.add("%" + projectName.trim() + "%");
        }
        if (projectNo != null && !projectNo.isBlank()) {
            sql.append(" AND project_no = ?");
            args.add(projectNo.trim());
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        sql.append(" ORDER BY id DESC LIMIT 20");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), args.toArray());

        if (rows.isEmpty()) {
            return "没有找到符合条件的项目。";
        }

        // 转成紧凑可读文本（模型能看懂，且不浪费 token）
        StringBuilder sb = new StringBuilder("找到 ").append(rows.size()).append(" 个项目：\n");
        for (Map<String, Object> row : rows) {
            sb.append("- 项目#").append(row.get("id"))
                    .append(" ").append(nvl(row.get("project_name")))
                    .append("（编号 ").append(nvl(row.get("project_no")))
                    .append("，状态 ").append(statusLabel(row.get("status")))
                    .append("，合同金额 ").append(nvl(row.get("contract_amount")))
                    .append("）\n");
        }
        return sb.toString();
    }

    private String text(JsonNode arguments, String field) {
        JsonNode n = arguments.get(field);
        return (n == null || n.isNull() || n.asText().isBlank()) ? null : n.asText();
    }

    private String nvl(Object o) {
        return o == null ? "" : o.toString();
    }

    private String statusLabel(Object status) {
        if (status == null) {
            return "未知";
        }
        switch (status.toString()) {
            case "0": return "草案";
            case "1": return "审批中";
            case "2": return "执行中";
            case "3": return "已完成";
            case "4": return "已终止";
            default: return status.toString();
        }
    }
}
