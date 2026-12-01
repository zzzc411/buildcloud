package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.chat.ChatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 查询转写（Query Rewriting，W8 plan-sp-rag-optimization E3）
 *
 * <h3>要解决的问题</h3>
 * <p>用户真实提问与知识库表述之间常有巨大鸿沟：</p>
 * <table>
 *   <tr><th>用户问法</th><th>知识库写法</th><th>字面重叠</th></tr>
 *   <tr><td>「东西进工地要查啥？」</td><td>「材料进场必须核验合格证」</td><td><b>几乎为零</b></td></tr>
 *   <tr><td>「浇完混凝土多久能不管它」</td><td>「混凝土浇筑后应在 12 小时内开始养护」</td><td>低</td></tr>
 *   <tr><td>「电线谁能动」</td><td>「临时用电必须由持证电工操作」</td><td>低</td></tr>
 * </table>
 *
 * <p>W8 实测（E4b）：BM25 在 L3 口语化层的 Recall 只有 <b>50%</b>，
 * 而 embedding 有 100%——说明向量已经能处理一部分。但**向量也有盲区**：
 * 指代（「它」「这个」）、多意图（「A 和 B 分别怎么样」）、术语缺失（用户不知道专业说法）。</p>
 *
 * <h3>转写做什么</h3>
 * <pre>
 *   原问题：「东西进工地要查啥？」
 *      ↓ LLM 改写（补充术语 + 展开指代 + 拆分多意图）
 *   转写后：「材料进场验收需要核验哪些文件和资料？」
 *      ↓ 检索
 *   命中率提升
 * </pre>
 *
 * <h3>代价（必须权衡）</h3>
 * <ul>
 *   <li><b>多一次 LLM 调用</b>：延迟 +300~800ms，成本 +100 token/次；</li>
 *   <li><b>可能改写失真</b>：LLM 理解错了会把查询带偏（比不改还差）。</li>
 * </ul>
 * <p>所以必须用数据证明它值不值——这正是 E3 实验的目的。</p>
 *
 * <h3>为什么用「保守改写」策略</h3>
 * <p>提示词明确要求：<b>保留原意、只补充术语、不添加约束</b>。
 * 因为改写的目的是「让检索更好命中」，不是「重新理解需求」。
 * 过度改写会让原来能命中的查询反而失败。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class QueryRewriter {

    /**
     * 转写提示词
     *
     * <p>设计要点：</p>
     * <ul>
     *   <li><b>只做一件事</b>：改写成检索友好的查询，不做问答；</li>
     *   <li><b>强制保留原意</b>：明确禁止添加原问题没有的约束；</li>
     *   <li><b>补充专业术语</b>：把口语说法映射到规范用语；</li>
     *   <li><b>输出极简</b>：只要一行改写结果，不要解释（省 token）。</li>
     * </ul>
     */
    private static final String REWRITE_PROMPT = """
            你是建筑工程项目管理领域的检索助手。你的任务是把用户的口语化问题改写成**检索友好的查询语句**。

            改写规则（严格遵守）：
            1. **保留原意**：不要添加原问题没有的限制条件、时间、数量；
            2. **补充专业术语**：把口语说法换成规范用语（如「东西进工地」→「材料进场」，「戴啥」→「佩戴什么防护用品」）；
            3. **展开指代**：把「它」「这个」「那个」换成它实际指代的对象；
            4. **拆分多意图**：如果问题问了两件事，改成两句，用「；」分隔；
            5. **不要回答问题**，只输出改写后的查询；
            6. **只输出一行**，不要任何解释、前缀、引号。

            用户问题：%s

            改写后的查询：
            """;

    private final ChatService chatService;
    private final AiProperties aiProperties;

    public QueryRewriter(ChatService chatService, AiProperties aiProperties) {
        this.chatService = chatService;
        this.aiProperties = aiProperties;
    }

    /**
     * 改写查询
     *
     * @param original 原始问题
     * @return 改写结果（失败时返回原问题，保证主链路不中断）
     */
    public RewriteResult rewrite(String original) {
        RewriteResult result = new RewriteResult();
        result.setOriginal(original);

        if (original == null || original.isBlank()) {
            result.setRewrittenText("");
            result.setDidRewrite(false);
            return result;
        }

        long start = System.currentTimeMillis();
        try {
            ChatService.ChatResponse resp = chatService.chat(List.of(
                    ChatService.ChatMessage.user(String.format(REWRITE_PROMPT, original))));
            String rewritten = clean(resp.getContent());
            // 清洗后为空 或 长得离谱（说明模型没听话）→ 回退原问题
            if (rewritten.isBlank() || rewritten.length() > original.length() * 3 + 50) {
                log.warn("[rewrite][改写结果异常，回退原问题] original={} rewritten={}",
                        abbreviate(original), abbreviate(rewritten));
                result.setRewrittenText(original);
                result.setDidRewrite(false);
            } else {
                result.setRewrittenText(rewritten);
                result.setDidRewrite(!rewritten.equals(original));
            }
            result.setPromptTokens(resp.getPromptTokens());
            result.setCompletionTokens(resp.getCompletionTokens());
        } catch (Exception e) {
            // 转写失败不应影响检索：回退原问题（这是最重要的降级设计）
            log.error("[rewrite][改写失败，回退原问题]", e);
            result.setRewrittenText(original);
            result.setDidRewrite(false);
        }
        result.setLatencyMs(System.currentTimeMillis() - start);
        return result;
    }

    /**
     * 清洗模型输出：去掉引号、前缀、多余空白
     */
    private String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        // 去掉常见前缀
        for (String prefix : new String[]{"改写后的查询：", "改写后：", "查询：", "改写："}) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length()).trim();
            }
        }
        // 去掉包裹的引号
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("「") && s.endsWith("」"))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        // 只取第一行（防止模型输出多行解释）
        int newline = s.indexOf('\n');
        if (newline > 0) {
            s = s.substring(0, newline).trim();
        }
        return s;
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 40 ? s : s.substring(0, 40) + "...");
    }

    /**
     * 改写结果
     */
    @lombok.Data
    public static class RewriteResult {
        private String original;
        /** 改写后的查询文本 */
        private String rewrittenText;
        /** 是否真的发生了有效改写（false 表示回退原问题或改写无效） */
        private boolean didRewrite;
        private Integer promptTokens;
        private Integer completionTokens;
        private Long latencyMs;
    }
}
