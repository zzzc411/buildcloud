package com.buildcloud.ai.service.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 评测运行器单元测试（W8-P12，P5）
 *
 * <p>只测工具匹配逻辑与用例集结构（不调真实模型，零成本）。</p>
 *
 * @author buildcloud
 */
public class AgentEvalRunnerTest {

    /** 直接测 matchTools，需要绕过构造器对 AgentLoopService 的依赖 */
    private final AgentEvalRunner runner = new AgentEvalRunner(null);

    @Test
    @DisplayName("期望为空 + 实际为空 → 正确")
    public void testNoToolExpectedNoToolCalled() {
        assertTrue(runner.matchTools(List.of(), List.of()));
        assertTrue(runner.matchTools(null, null));
    }

    @Test
    @DisplayName("期望为空 + 实际调了 → 错误（误用）")
    public void testNoToolExpectedButCalled() {
        assertFalse(runner.matchTools(List.of(), List.of("query_project")));
    }

    @Test
    @DisplayName("期望工具 + 实际调了 → 正确")
    public void testExpectedToolCalled() {
        assertTrue(runner.matchTools(List.of("query_project"), List.of("query_project")));
    }

    @Test
    @DisplayName("期望工具 + 实际没调 → 错误")
    public void testExpectedToolNotCalled() {
        assertFalse(runner.matchTools(List.of("query_project"), List.of()));
    }

    @Test
    @DisplayName("允许额外调用：期望 1 个，实际调 2 个 → 仍算对")
    public void testExtraCallsAllowed() {
        assertTrue(runner.matchTools(
                List.of("query_project"),
                List.of("query_project", "query_material_stock")),
                "多调一次做交叉验证应算对");
    }

    @Test
    @DisplayName("期望多个工具：必须全部都调")
    public void testMultipleExpected() {
        List<String> expected = List.of("query_project", "query_material_stock");
        assertTrue(runner.matchTools(expected, List.of("query_project", "query_material_stock")));
        assertFalse(runner.matchTools(expected, List.of("query_project")),
                "少调一个应判错");
    }

    @Test
    @DisplayName("用例集结构完整：编号唯一、分层正确")
    public void testCaseSetStructure() {
        List<AgentEvalCaseSet.AgentCase> cases = AgentEvalCaseSet.all();

        assertFalse(cases.isEmpty(), "用例集不应为空");
        assertTrue(cases.size() >= 10, "至少 10 例，实际 " + cases.size());

        // 编号唯一
        List<String> ids = new ArrayList<>();
        for (AgentEvalCaseSet.AgentCase c : cases) {
            assertFalse(ids.contains(c.id), "编号重复: " + c.id);
            ids.add(c.id);
            assertNotNull(c.question, c.id + " 缺问题");
            assertFalse(c.question.isBlank(), c.id + " 问题为空");
            assertNotNull(c.level, c.id + " 缺分层");
        }
    }

    @Test
    @DisplayName("用例集覆盖四类场景：该调/不该调/多工具/异常")
    public void testCaseSetCoverage() {
        List<AgentEvalCaseSet.AgentCase> cases = AgentEvalCaseSet.all();

        long expectToolCases = cases.stream().filter(AgentEvalCaseSet.AgentCase::expectsToolCall).count();
        long noToolCases = cases.size() - expectToolCases;

        assertTrue(expectToolCases >= 4, "应有足够「该调工具」用例，实际 " + expectToolCases);
        assertTrue(noToolCases >= 3, "应有足够「不该调工具」用例，实际 " + noToolCases);

        // 分层覆盖
        boolean hasL3 = cases.stream().anyMatch(c -> "L3".equals(c.level));
        assertTrue(hasL3, "应有 L3（不该调工具）用例");
        boolean hasL4 = cases.stream().anyMatch(c -> "L4".equals(c.level));
        assertTrue(hasL4, "应有 L4（异常输入）用例");
    }

    @Test
    @DisplayName("levelOf：能正确取出用例的分层")
    public void testLevelOf() {
        assertEquals("L1", AgentEvalCaseSet.levelOf("A01"));
        assertEquals("L3", AgentEvalCaseSet.levelOf("A08"));
        assertEquals("unknown", AgentEvalCaseSet.levelOf("不存在的编号"));
    }
}
