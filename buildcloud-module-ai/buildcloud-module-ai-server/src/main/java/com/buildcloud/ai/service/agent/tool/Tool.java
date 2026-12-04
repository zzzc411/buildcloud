package com.buildcloud.ai.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * AI Agent 工具抽象（W8-P12）
 *
 * <h3>一个工具 = 「给模型看的定义」 + 「模型调用时执行的逻辑」</h3>
 *
 * <p>模型看不到你的代码，它只能看到 {@link #definition()} 返回的 JSON Schema。
 * 所以描述的质量直接决定模型「什么时候调用、传什么参数」——这是工具正确性的第一要素。</p>
 *
 * <h3>安全铁律（所有工具必须遵守，否则禁止上线）</h3>
 * <ul>
 *   <li><b>只读</b>：第一期工具全是查询，绝不给模型写数据的入口；</li>
 *   <li><b>不拼 SQL</b>：模型只传参数，SQL 在实现内部用参数化查询生成；</li>
 *   <li><b>强制租户</b>：tenantId 从 ToolContext 注入（不经过模型），实现内必须拼进 WHERE；</li>
 *   <li><b>限制行数</b>：每工具硬编码 LIMIT，防止结果撑爆上下文；</li>
 *   <li><b>查无数据如实说</b>：返回结构化「未找到」，绝不编造。</li>
 * </ul>
 *
 * @author buildcloud
 */
public interface Tool {

    /**
     * 工具名（唯一，模型用它来点名调用）
     *
     * <p>命名用 snake_case 小写，与 OpenAI function calling 惯例一致。</p>
     */
    String name();

    /**
     * 工具描述（给模型看的，写清「做什么 + 何时用」）
     *
     * <p>反例：{@code "查询库存"}——太泛。正例：
     * {@code "查询某项目某物料的当前库存（可用数量和锁定数量）。当用户问库存、还剩多少、有没有货时使用。"}</p>
     */
    String description();

    /**
     * 入参 JSON Schema（给模型看的，决定它如何填参数）
     *
     * <p>返回的字符串会被原样放进 {@code tools[].function.parameters}，
     * 必须是合法的 JSON Schema（type=object 的字符串形式）。</p>
     */
    String parametersSchema();

    /**
     * 是否属于高危操作，需要人工确认（W8-P16，P5）
     *
     * <p><b>什么算高危</b>：会产生副作用、且不可轻易撤销的操作，例如删除数据、提交审批、
     * 发起付款。查询类工具一律 {@code false}。</p>
     *
     * <p><b>为什么默认 false</b>：绝大多数工具是只读查询，让每个实现都写一遍
     * {@code return false} 是噪音。只有真正高危的才主动覆写。</p>
     *
     * @return true 表示执行前必须经用户确认
     */
    default boolean requiresConfirmation() {
        return false;
    }

    /**
     * 高危操作的确认提示文案（给用户看的）
     *
     * <p>只在 {@link #requiresConfirmation()} 为 true 时有意义。应该写清
     * **要做什么、影响什么**，让用户能判断该不该批准。</p>
     */
    default String confirmationMessage() {
        return "该操作需要确认";
    }

    /**
     * 执行工具
     *
     * @param arguments 模型传来的参数（已解析为 JSON，是 {@code parametersSchema} 定义的结构）
     * @param context   工具上下文（含 tenantId 等，模型不可见）
     * @return 执行结果（会作为 tool 消息回传给模型，应是可读文本）
     */
    String execute(JsonNode arguments, ToolContext context);

    /**
     * 工具上下文：携带模型不可见、但工具执行必需的数据
     *
     * <p>最关键的是 tenantId——多租户隔离不能靠模型传，只能靠这里注入。</p>
     */
    @lombok.Data
    class ToolContext {
        private Long tenantId;
        private Long userId;
        private Long sessionId;

        public static ToolContext of(Long tenantId) {
            ToolContext c = new ToolContext();
            c.setTenantId(tenantId);
            return c;
        }
    }
}
