package com.buildcloud.ai.service.prompt;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统提示词管理器（W8-P12，P5）
 *
 * <h3>为什么要版本化</h3>
 * <p>提示词是这个 Agent 最重要的「行为定义」——改一句话，工具调用率、拒答率、回答风格都会变。
 * 硬编码在 Java 字符串里有三个问题：</p>
 * <ol>
 *   <li><b>改提示词要重新编译</b>，迭代慢；</li>
 *   <li><b>无法追溯</b>——历史对话记录里不知道自己当时用的是哪版提示词；</li>
 *   <li><b>无法对比</b>——想 A/B 测试两个提示词，得改代码。</li>
 * </ol>
 *
 * <h3>设计</h3>
 * <ul>
 *   <li>提示词存在 {@code resources/prompts/system-prompt-v{N}.md}；</li>
 *   <li>当前生效版本由配置 {@code buildcloud.ai.prompt.version} 指定（默认 v1）；</li>
 *   <li>加载后缓存在内存（文件不变，重复读 IO 没意义）；</li>
 *   <li>把版本号暴露给调用方，落库到消息记录里，便于事后对照评测。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class PromptManager {

    /** 默认版本 */
    private static final String DEFAULT_VERSION = "v1";
    /** 资源路径模板 */
    private static final String PATH_TEMPLATE = "prompts/system-prompt-%s.md";

    /** 版本 → 提示词内容（缓存，避免每次请求读文件） */
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /** 当前生效版本 */
    private final String currentVersion;

    public PromptManager(
            @org.springframework.beans.factory.annotation.Value("${buildcloud.ai.prompt.version:v1}")
            String version) {
        this.currentVersion = (version == null || version.isBlank()) ? DEFAULT_VERSION : version.trim();
        log.info("[PromptManager][当前提示词版本={}]", this.currentVersion);
    }

    /**
     * 取当前生效的系统提示词
     *
     * <p>文件缺失时返回一个内置的兜底提示词（而不是抛异常）——提示词加载失败
     * 不该让整个问答不可用。</p>
     */
    public String getSystemPrompt() {
        return getSystemPrompt(currentVersion);
    }

    /** 取指定版本的提示词 */
    public String getSystemPrompt(String version) {
        String v = (version == null || version.isBlank()) ? DEFAULT_VERSION : version;
        return cache.computeIfAbsent(v, this::load);
    }

    /** 当前版本号（落库用） */
    public String getCurrentVersion() {
        return currentVersion;
    }

    private String load(String version) {
        String path = String.format(PATH_TEMPLATE, version);
        ClassPathResource resource = new ClassPathResource(path);
        if (!resource.exists()) {
            log.error("[load][提示词文件不存在 path={}，使用内置兜底]", path);
            return FALLBACK_PROMPT;
        }
        try (InputStream in = resource.getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            log.info("[load][已加载提示词 version={} 字数={}]", version, content.length());
            return content;
        } catch (IOException e) {
            log.error("[load][读取提示词失败 path={}，使用内置兜底]", path, e);
            return FALLBACK_PROMPT;
        }
    }

    /**
     * 内置兜底提示词
     *
     * <p>只有最核心的三条规则：角色、不编造、用工具。保证即使文件全丢也不会产生幻觉回答。</p>
     */
    private static final String FALLBACK_PROMPT =
            "你是筑云平台的智能助手。需要业务数据时调用工具查询，"
                    + "查不到就如实说未找到，绝不编造数字。用简体中文简洁回答。";
}
