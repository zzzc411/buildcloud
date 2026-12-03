package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 申领单查询工具（W8-P12）
 *
 * <p>查询 {@code bc_requisition} 表。申领单状态是核心业务流程，也是演示「AI 查结构化数据」
 * 的好入口——问「某张单什么状态」直接查库。</p>
 *
 * @author buildcloud
 */
public class QueryRequisitionTool implements Tool {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public QueryRequisitionTool(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "query_requisition";
    }

    @Override
    public String description() {
        return "查询申领单信息。当用户问「申领单」「领料单」「这张单什么状态」「申领记录」时使用。"
                + "可按申领单号（reqNo，精确）或状态过滤。";
    }

    @Override
    public String parametersSchema() {
        return "{"
                + "\"type\":\"object\","
                + "\"properties\":{"
                + "\"reqNo\":{\"type\":\"string\",\"description\":\"申领单号，精确匹配，可空\"},"
                + "\"status\":{\"type\":\"integer\",\"description\":\"状态：0草稿 1审批中 2已扣减 3已驳回 4已取消，可空\"}"
                + "},"
                + "\"required\":[]"
                + "}";
    }

    @Override
    public String execute(JsonNode arguments, ToolContext context) {
        String reqNo = arguments.hasNonNull("reqNo") && !arguments.get("reqNo").asText().isBlank()
                ? arguments.get("reqNo").asText() : null;
        Integer status = arguments.hasNonNull("status") ? arguments.get("status").asInt() : null;

        // 两个参数都空 → 提示模型补一个，避免无差别查全部
        if (reqNo == null && status == null) {
            return "错误：请至少提供申领单号（reqNo）或状态（status）之一，否则无法定位要查的申领单。";
        }

        StringBuilder sql = new StringBuilder(
                "SELECT id, req_no, project_id, applicant_user_id, status, create_time "
                        + "FROM bc_requisition WHERE deleted = 0 AND tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(context.getTenantId() == null ? 0L : context.getTenantId());

        if (reqNo != null) {
            sql.append(" AND req_no = ?");
            args.add(reqNo);
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        sql.append(" ORDER BY id DESC LIMIT 20");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), args.toArray());

        if (rows.isEmpty()) {
            return "没有找到符合条件的申领单。";
        }

        StringBuilder sb = new StringBuilder("找到 ").append(rows.size()).append(" 张申领单：\n");
        for (Map<String, Object> row : rows) {
            sb.append("- 单号 ").append(nvl(row.get("req_no")))
                    .append("（项目#").append(nvl(row.get("project_id")))
                    .append("，状态 ").append(statusLabel(row.get("status"))).append("）\n");
        }
        return sb.toString();
    }

    private String nvl(Object o) {
        return o == null ? "" : o.toString();
    }

    private String statusLabel(Object status) {
        if (status == null) {
            return "未知";
        }
        switch (status.toString()) {
            case "0": return "草稿";
            case "1": return "审批中";
            case "2": return "已扣减";
            case "3": return "已驳回";
            case "4": return "已取消";
            default: return status.toString();
        }
    }
}
