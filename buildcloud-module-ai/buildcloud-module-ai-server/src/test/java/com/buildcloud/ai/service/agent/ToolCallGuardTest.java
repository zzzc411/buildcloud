package com.buildcloud.ai.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工具调用保护单元测试（W8-P16，P1）
 *
 * @author buildcloud
 */
public class ToolCallGuardTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("正常调用放行")
    public void testAllowNormal() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        assertNull(guard.checkAndReserve("query_project", "{\"status\":2}"));
        assertEquals(1, guard.getTotalCalls());
        assertEquals(0, guard.getRejections().size());
    }

    @Test
    @DisplayName("重复调用（同工具同参数）被拒")
    public void testRejectDuplicate() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        assertNull(guard.checkAndReserve("query_project", "{\"status\":2}"));

        String rejected = guard.checkAndReserve("query_project", "{\"status\":2}");
        assertNotNull(rejected, "同参数重复调用应被拒");
        assertTrue(rejected.contains("已经用相同参数调用过"));
        assertEquals(1, guard.getRejections().size());
        assertEquals("DUPLICATE", guard.getRejections().get(0).getCode());
    }

    @Test
    @DisplayName("参数顺序不同但内容相同 → 也算重复（关键：JSON 规范化）")
    public void testRejectDuplicateWithDifferentKeyOrder() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        assertNull(guard.checkAndReserve("query_material_stock", "{\"projectId\":8001,\"materialId\":8001}"));

        // key 顺序颠倒，语义相同
        String rejected = guard.checkAndReserve(
                "query_material_stock", "{\"materialId\":8001,\"projectId\":8001}");
        assertNotNull(rejected, "参数顺序不同但内容相同也应判定为重复");
        assertEquals("DUPLICATE", guard.getRejections().get(0).getCode());
    }

    @Test
    @DisplayName("换参数则不算重复")
    public void testDifferentArgsNotDuplicate() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        assertNull(guard.checkAndReserve("query_project", "{\"status\":2}"));
        assertNull(guard.checkAndReserve("query_project", "{\"status\":3}"),
                "参数不同不该被拒");
        assertEquals(2, guard.getTotalCalls());
    }

    @Test
    @DisplayName("单工具超过 3 次被拒")
    public void testPerToolLimit() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        // 3 次不同参数（避开重复检测）
        assertNull(guard.checkAndReserve("query_project", "{\"status\":1}"));
        assertNull(guard.checkAndReserve("query_project", "{\"status\":2}"));
        assertNull(guard.checkAndReserve("query_project", "{\"status\":3}"));

        String rejected = guard.checkAndReserve("query_project", "{\"status\":4}");
        assertNotNull(rejected, "第 4 次应被拒");
        assertTrue(rejected.contains("已被调用 3 次"));
        assertEquals("PER_TOOL_LIMIT", guard.getRejections().get(0).getCode());
    }

    @Test
    @DisplayName("总调用超过 10 次被拒")
    public void testTotalLimit() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        // 用不同工具+不同参数凑够 10 次
        for (int i = 0; i < 10; i++) {
            assertNull(guard.checkAndReserve("tool_" + i, "{}"), "第 " + (i + 1) + " 次应放行");
        }
        String rejected = guard.checkAndReserve("tool_x", "{}");
        assertNotNull(rejected, "第 11 次应被拒");
        assertTrue(rejected.contains("总数已达上限"));
        assertEquals("TOTAL_LIMIT", guard.getRejections().get(0).getCode());
    }

    @Test
    @DisplayName("JSON 规范化：嵌套对象也排序")
    public void testNormalizeNestedJson() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        String a = guard.normalizeJson("{\"b\":{\"z\":1,\"y\":2},\"a\":3}");
        String b = guard.normalizeJson("{\"a\":3,\"b\":{\"y\":2,\"z\":1}}");
        assertEquals(a, b, "嵌套对象的 key 也应排序后相同");
    }

    @Test
    @DisplayName("非法 JSON 不抛异常（保守处理）")
    public void testInvalidJson() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        // 不合法 JSON：应能正常处理，不崩溃
        assertNotNull(guard.normalizeJson("not-json"));
        assertNull(guard.checkAndReserve("query_project", "not-json"),
                "非法 JSON 在保护层放行（真正执行时有 isLegalJson 检查）");
    }

    @Test
    @DisplayName("快照包含完整统计")
    public void testSnapshot() {
        ToolCallGuard guard = new ToolCallGuard(mapper);
        guard.checkAndReserve("query_project", "{\"status\":1}");
        guard.checkAndReserve("query_project", "{\"status\":1}");   // 重复被拒

        var snap = guard.snapshot();
        assertEquals(1, snap.get("totalCalls"));
        assertEquals(10, snap.get("maxTotalCalls"));
        assertEquals(3, snap.get("maxCallsPerTool"));
        assertEquals(1, snap.get("rejectionCount"));
        assertNotNull(snap.get("perToolCount"));
    }
}
