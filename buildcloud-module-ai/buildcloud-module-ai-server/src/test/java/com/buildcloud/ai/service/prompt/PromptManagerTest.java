package com.buildcloud.ai.service.prompt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提示词管理器单元测试（W8-P12，P5）
 *
 * @author buildcloud
 */
public class PromptManagerTest {

    @Test
    @DisplayName("加载 v1 提示词：应从 resources 读到内容")
    public void testLoadV1() {
        PromptManager pm = new PromptManager("v1");
        String prompt = pm.getSystemPrompt();

        assertNotNull(prompt);
        assertFalse(prompt.isBlank(), "提示词不应为空");
        assertTrue(prompt.contains("筑云"), "应包含项目名");
        assertTrue(prompt.contains("未找到") || prompt.contains("绝不编造"), "应包含不编造约束");
        assertEquals("v1", pm.getCurrentVersion());
    }

    @Test
    @DisplayName("不存在的版本：应返回内置兜底而非抛异常")
    public void testFallbackOnMissingVersion() {
        PromptManager pm = new PromptManager("v999");
        String prompt = pm.getSystemPrompt();

        assertNotNull(prompt, "不该返回 null");
        assertFalse(prompt.isBlank(), "不该返回空");
        // 兜底提示词应该也包含核心约束
        assertTrue(prompt.contains("未找到") || prompt.contains("编造"), "兜底应含不编造约束");
    }

    @Test
    @DisplayName("空版本参数：应回退到默认 v1")
    public void testBlankVersion() {
        PromptManager pm = new PromptManager("");
        assertEquals("v1", pm.getCurrentVersion(), "空版本应回退 v1");
        assertFalse(pm.getSystemPrompt().isBlank());
    }

    @Test
    @DisplayName("null 版本参数：应回退到默认 v1")
    public void testNullVersion() {
        PromptManager pm = new PromptManager(null);
        assertEquals("v1", pm.getCurrentVersion());
    }

    @Test
    @DisplayName("缓存：同一版本多次读取返回同一内容")
    public void testCache() {
        PromptManager pm = new PromptManager("v1");
        String first = pm.getSystemPrompt();
        String second = pm.getSystemPrompt();
        // 内容应一致（缓存命中，不重新读文件）
        assertEquals(first, second);
        // 同一实例（说明走了 computeIfAbsent 缓存）
        assertSame(first, second, "应命中缓存返回同一对象");
    }

    @Test
    @DisplayName("指定版本读取：getSystemPrompt(version) 可读任意版本")
    public void testLoadSpecificVersion() {
        PromptManager pm = new PromptManager("v1");
        String v1 = pm.getSystemPrompt("v1");
        assertFalse(v1.isBlank());
        // 当前版本不受影响
        assertEquals("v1", pm.getCurrentVersion());
    }
}
