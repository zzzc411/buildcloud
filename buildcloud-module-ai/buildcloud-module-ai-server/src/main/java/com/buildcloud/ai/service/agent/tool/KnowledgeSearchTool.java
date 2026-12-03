package com.buildcloud.ai.service.agent.tool;

import com.buildcloud.ai.service.qa.QaAnswer;
import com.buildcloud.ai.service.qa.QaService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * 知识库检索工具（W8-P13）
 *
 * <h3>为什么要把 RAG 也做成工具</h3>
 * <p>在把 RAG 封装成工具之前，问答链路是**两条独立的路径**：</p>
 * <pre>
 *   前端 → QaService（纯 RAG 检索）        ← 只能查知识库
 *   测试 → AgentLoopService（工具循环）    ← 只能查结构化数据
 * </pre>
 * <p>用户问「项目 8001 的库存还剩多少，要不要补货？」，需要**同时**：
 * 查数据库拿库存数字，再查知识库看安全库存规定。这两件事必须由**一个 Agent 决策**。</p>
 *
 * <h3>关键设计：工具返回带引用的结构化结果</h3>
 * <p>普通的 RAG 直接把 chunk 塞进提示词，模型看到的是「上下文」。而工具模式下，
 * 知识库变成了模型**主动调用**的选项之一——它需要自己判断「这个问题要不要查规范」。</p>
 *
 * @author buildcloud
 */
@Slf4j
public class KnowledgeSearchTool implements Tool {

    /** 单次最多返回的引用条数（控制 token） */
    private static final int MAX_REFS = 3;

    private final QaService qaService;
    private final Long tenantId;

    public KnowledgeSearchTool(QaService qaService, Long tenantId) {
        this.qaService = qaService;
        this.tenantId = tenantId;
    }

    @Override
    public String name() {
        return "search_knowledge_base";
    }

    @Override
    public String description() {
        return "检索建筑工程规范知识库，返回规范条文原文与出处。\n"
                + "【何时使用】用户问「规范要求」「标准怎么规定」「多少数量/时间/比例」"
                + "「应该怎么做」「验收标准」等**规范类问题**时使用。\n"
                + "【不要用】用户问具体项目/库存/申领单等**业务数据**时，用对应的数据查询工具。\n"
                + "【注意】本工具返回的是规范原文摘录，回答时应注明出处。";
    }

    @Override
    public String parametersSchema() {
        return "{"
                + "\"type\":\"object\","
                + "\"properties\":{"
                + "\"query\":{\"type\":\"string\",\"description\":\"检索关键词或问题，例如：灌注桩试件留置数量\"}"
                + "},"
                + "\"required\":[\"query\"]"
                + "}";
    }

    @Override
    public String execute(JsonNode arguments, ToolContext context) {
        String query = arguments.hasNonNull("query") ? arguments.get("query").asText() : "";
        if (query.isBlank()) {
            return "错误：缺少必填参数 query（要检索的问题或关键词）。";
        }

        try {
            // 调用现有 RAG 链路（向量 + 关键词混合检索 + rerank）
            QaAnswer answer = qaService.answer(query, tenantId, null);

            if (Boolean.TRUE.equals(answer.getRejected())) {
                return "知识库中没有找到与「" + query + "」相关的内容。"
                        + (answer.getRejectReason() == null ? "" : "（原因：" + answer.getRejectReason() + "）");
            }

            StringBuilder sb = new StringBuilder();
            sb.append("知识库检索结果：\n");

            // 优先给原文片段（模型的判断依据），再给生成好的答案作为参考
            if (answer.getReferences() != null && !answer.getReferences().isEmpty()) {
                sb.append("\n【规范条文原文】\n");
                int count = 0;
                for (QaAnswer.Reference ref : answer.getReferences()) {
                    if (count++ >= MAX_REFS) {
                        break;
                    }
                    sb.append("[").append(ref.getIndex()).append("] ");
                    if (ref.getSnippet() != null) {
                        sb.append(ref.getSnippet()).append("\n");
                    }
                }
            }

            if (answer.getContent() != null && !answer.getContent().isBlank()) {
                sb.append("\n【系统检索摘要】\n").append(answer.getContent()).append("\n");
            }

            log.info("[KnowledgeSearchTool][query={} refs={}]", query,
                    answer.getReferences() == null ? 0 : answer.getReferences().size());
            return sb.toString();

        } catch (Exception e) {
            log.error("[KnowledgeSearchTool][检索失败 query={}]", query, e);
            return "知识库检索失败：" + e.getMessage();
        }
    }
}
