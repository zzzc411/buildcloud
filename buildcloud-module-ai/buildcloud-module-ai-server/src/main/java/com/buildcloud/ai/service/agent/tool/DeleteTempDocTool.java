package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;

/**
 * 删除临时文档工具（W8-P16，P5）——**高危操作演示**
 *
 * <h3>为什么需要这个工具</h3>
 * <p>人工确认机制如果没有「可被确认的操作」，就是死代码，无法验证。
 * 现有 4 个工具全是只读查询，所以这里加一个**真正有副作用**的演示工具。</p>
 *
 * <h3>它与真实删除的区别（务必看清）</h3>
 * <p><b>它不真删任何东西</b>——只在内存里记录「假装删了哪个临时文档」，
 * 用于验证「高危 → 弹确认 → 批准才执行 / 拒绝则不执行」的完整链路。</p>
 *
 * <p>为什么不直接接真实删除：删除是不可逆操作，在演示环境里让模型有真实删除能力
 * 风险太大（模型误判 + 用户误批准 = 数据丢失）。用假删除验证机制，机制对了再考虑接真操作。</p>
 *
 * @author buildcloud
 */
@Slf4j
public class DeleteTempDocTool implements Tool {

    /** 假装被删除的文档（进程内记录，重启即清） */
    private static final java.util.Set<String> DELETED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Override
    public String name() {
        return "delete_temp_document";
    }

    @Override
    public String description() {
        return "删除一个临时文档（演示用的高危操作）。"
                + "【何时使用】仅当用户明确要求「删除」「移除」某个临时文件时使用。"
                + "【注意】本操作需要用户确认后才会真正执行。";
    }

    @Override
    public String parametersSchema() {
        return "{"
                + "\"type\":\"object\","
                + "\"properties\":{"
                + "\"docName\":{\"type\":\"string\",\"description\":\"要删除的临时文档名称\"}"
                + "},"
                + "\"required\":[\"docName\"]"
                + "}";
    }

    /**
     * 高危：需要人工确认
     */
    @Override
    public boolean requiresConfirmation() {
        return true;
    }

    @Override
    public String confirmationMessage() {
        return "删除文档是不可撤销的操作，确认要删除吗？";
    }

    @Override
    public String execute(JsonNode arguments, ToolContext context) {
        String docName = arguments.hasNonNull("docName") ? arguments.get("docName").asText() : "";
        if (docName.isBlank()) {
            return "错误：缺少必填参数 docName。";
        }
        DELETED.add(docName);
        log.info("[delete_temp_document][演示删除 tenant={} doc={}]", context.getTenantId(), docName);
        return "已删除临时文档「" + docName + "」。（演示操作：仅记录，未真实删除文件）";
    }

    /** 供测试断言：某文档是否已被「删除」 */
    public static boolean isDeleted(String docName) {
        return DELETED.contains(docName);
    }

    /** 供测试清理 */
    public static void clear() {
        DELETED.clear();
    }
}
