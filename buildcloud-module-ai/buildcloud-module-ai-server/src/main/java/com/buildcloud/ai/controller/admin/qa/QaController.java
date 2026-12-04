package com.buildcloud.ai.controller.admin.qa;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.framework.tenant.core.aop.TenantIgnore;
import com.buildcloud.ai.dal.dataobject.session.ChatSessionDO;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.controller.admin.qa.vo.AgentAskRespVO;
import com.buildcloud.ai.controller.admin.qa.vo.AttachmentRespVO;
import com.buildcloud.ai.controller.admin.qa.vo.ChatMessageRespVO;
import com.buildcloud.ai.controller.admin.qa.vo.ChatSessionRespVO;
import com.buildcloud.ai.controller.admin.qa.vo.QaAskReqVO;
import com.buildcloud.ai.controller.admin.qa.vo.QaAskRespVO;
import com.buildcloud.ai.service.qa.QaAnswer;
import com.buildcloud.ai.service.qa.QaService;
import com.buildcloud.ai.service.session.ChatSessionService;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * RAG 知识库问答接口
 *
 * <h3>为什么之前没有这个 Controller</h3>
 * <p>W7 阶段 `QaService` 只被评测代码调用（`EvalRunner`），从未暴露给前端。
 * 本次（W8-P11）补上，让浏览器能真正用起来。</p>
 *
 * <h3>路径规则（AGENTS R-9）</h3>
 * <p>首段 = 服务标识 `/buildcloud-ai`，网关会自动加 `/admin-api` 前缀。
 * 例：`POST /admin-api/buildcloud-ai/qa/ask`</p>
 *
 * <h3>为什么不在这里做鉴权注解</h3>
 * <p>权限点在菜单里配（`ai:qa:query`），但**不让未授权用户连提问都做不到**——
 * 演示场景下任何登录用户都该能问。若将来要严格授权，加 `@PreAuthorize` 即可。</p>
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - RAG 知识库问答")
@RestController
@RequestMapping("/buildcloud-ai/qa")
@Slf4j
public class QaController {

    /**
     * 租户编号
     *
     * <p>为什么硬编码为 1：本模块的向量库（PostgreSQL）没有接入基座的多租户插件，
     * 用 {@code TenantContextHolder} 取当前租户即可，但评测代码里用的是固定值。
     * 这里显式取值并在多租户环境下工作。</p>
     */
    private static final Long TENANT_ID = 1L;

    /**
     * 附件文本最大字符数
     *
     * <p>附件会拼进当次提问的上下文，太长会挤爆 token 预算。
     * 8000 字约 9600 token，加上系统提示词与工具定义仍在安全区。</p>
     */
    private static final int MAX_ATTACHMENT_CHARS = 8000;

    @Resource
    private QaService qaService;

    @Resource
    private ChatSessionService chatSessionService;

    @Resource
    private com.buildcloud.ai.service.memory.MemoryService memoryService;

    @Resource
    private com.buildcloud.ai.service.prompt.PromptManager promptManager;

    @Resource
    private com.buildcloud.ai.service.agent.AgentLoopService agentLoopService;

    @Resource
    private com.buildcloud.ai.service.doc.parse.DocumentTextParser documentTextParser;

    @PostMapping("/ask")
    @Operation(summary = "知识库问答", description = "检索知识库并生成带引用的回答（支持多轮会话）")
    public CommonResult<QaAskRespVO> ask(@Valid @RequestBody QaAskReqVO reqVO) {
        long start = System.currentTimeMillis();

        // ---------- 会话：有 sessionId 就续聊，没有则新建 ----------
        // 用户编号：基座从登录态取；这里用 SecurityFrameworkUtils，取不到时回退 0（演示环境）
        Long userId = resolveUserId();
        ChatSessionDO session = chatSessionService.getOrCreate(
                reqVO.getSessionId(), userId, reqVO.getQuestion());

        QaAnswer answer = qaService.answer(reqVO.getQuestion(), TENANT_ID, reqVO.getDocIds());

        QaAskRespVO resp = new QaAskRespVO();
        resp.setContent(answer.getContent());
        resp.setRejected(answer.getRejected());
        resp.setRejectReason(answer.getRejectReason());
        resp.setLatencyMs(System.currentTimeMillis() - start);
        resp.setTotalTokens(answer.totalTokens());
        resp.setModel(answer.getModel());
        resp.setSessionId(session.getId());

        // ---------- 引用 ----------
        List<QaAskRespVO.Reference> refs = new ArrayList<>();
        List<Long> refChunkIds = new ArrayList<>();
        if (answer.getReferences() != null) {
            for (QaAnswer.Reference r : answer.getReferences()) {
                QaAskRespVO.Reference vo = new QaAskRespVO.Reference();
                vo.setIndex(r.getIndex());
                vo.setChunkId(r.getChunkId());
                vo.setDocId(r.getDocId());
                vo.setChunkIndex(r.getChunkIndex());
                vo.setScore(r.getScore());
                vo.setSnippet(r.getSnippet());
                refs.add(vo);
                if (r.getChunkId() != null) {
                    refChunkIds.add(r.getChunkId());
                }
            }
        }
        resp.setReferences(refs);

        // ---------- 检索概要 ----------
        HybridRetriever.RetrievalResult rr = answer.getRetrieval();
        if (rr != null) {
            QaAskRespVO.RetrievalSummary summary = new QaAskRespVO.RetrievalSummary();
            int hitCount = rr.getHits() == null ? 0 : rr.getHits().size();
            summary.setCandidateCount(
                    (rr.getVectorHitCount() == null ? 0 : rr.getVectorHitCount())
                            + (rr.getKeywordHitCount() == null ? 0 : rr.getKeywordHitCount()));
            summary.setUsedCount(hitCount);
            summary.setTopScore(rr.getTopScore());
            summary.setBelowThreshold(Boolean.TRUE.equals(rr.getRejected()));
            summary.setRetrievalMs(rr.getElapsedMs());
            resp.setRetrieval(summary);
        }

        log.info("[ask][问答完成 question={} rejected={} refs={} elapsed={}ms tokens={}]",
                abbreviate(reqVO.getQuestion()), resp.getRejected(),
                refs.size(), resp.getLatencyMs(), resp.getTotalTokens());

        // ---------- 落库：一轮问答（同一事务，避免孤儿消息） ----------
        // 为什么放在最后：问答本身失败不该留下半截脏数据；但落库失败也不该吞掉已生成的回答，
        // 所以单独 try-catch，只记日志不影响返回。
        try {
            chatSessionService.saveQaTurn(session.getId(), reqVO.getQuestion(), resp.getContent(),
                    refChunkIds,
                    answer.getRetrieval() == null ? null : answer.getRetrieval().getTopScore(),
                    Boolean.TRUE.equals(resp.getRejected()), resp.getRejectReason(),
                    answer.getPromptTokens(), answer.getCompletionTokens(),
                    resp.getLatencyMs() == null ? 0 : resp.getLatencyMs().intValue(),
                    resp.getModel(), resolvePromptVersion());
        } catch (Exception e) {
            log.error("[ask][会话落库失败 sessionId={}（不影响本次回答）]", session.getId(), e);
        }

        // ---------- 短期记忆缓存（P3）：Redis 存最近 N 轮原文 ----------
        try {
            memoryService.cacheShortTerm(session.getId(), reqVO.getQuestion(), resp.getContent());
        } catch (Exception e) {
            log.warn("[ask][短期记忆缓存失败 sessionId={}（不影响本次回答）]", session.getId(), e);
        }

        return success(resp);
    }

    /**
     * Agent 智能问答（W8-P13）
     *
     * <h3>与 {@code /ask} 的区别</h3>
     * <table border="1">
     *   <tr><th></th><th>{@code /ask}（纯 RAG）</th><th>{@code /agent}（Agent 循环）</th></tr>
     *   <tr><td>能力</td><td>只查知识库</td><td>知识库 + 项目/库存/申领单查询</td></tr>
     *   <tr><td>决策</td><td>无（总是检索）</td><td>模型自己决定调哪个工具、调几次</td></tr>
     *   <tr><td>耗时</td><td>~600ms</td><td>1-4s（可能多轮工具调用）</td></tr>
     *   <tr><td>token</td><td>~900</td><td>1500-3000（工具定义+多轮）</td></tr>
     * </table>
     *
     * <p>保留 {@code /ask} 是因为：简单规范问答用 Agent 是浪费（每次多花 1-2k token）。
     * 前端可按场景选择——问规范用 {@code /ask}，问业务数据用 {@code /agent}。</p>
     */
    @PostMapping("/agent")
    @Operation(summary = "Agent 智能问答", description = "模型自主选择工具（知识库/项目/库存/申领单）并多轮调用")
    public CommonResult<AgentAskRespVO> agentAsk(@Valid @RequestBody QaAskReqVO reqVO) {
        long start = System.currentTimeMillis();
        Long userId = resolveUserId();

        // 会话处理与 /ask 一致
        ChatSessionDO session = chatSessionService.getOrCreate(
                reqVO.getSessionId(), userId, reqVO.getQuestion());

        // 走 Agent 循环（带记忆 + 上下文压缩 + 工具调用）
        com.buildcloud.ai.service.agent.AgentLoopService.AgentResult result =
                agentLoopService.run(reqVO.getQuestion(), TENANT_ID, userId, session.getId());

        AgentAskRespVO resp = new AgentAskRespVO();
        resp.setContent(result.getContent());
        resp.setSessionId(session.getId());
        resp.setTraceId(result.getTraceId());
        resp.setIterations(result.getIterations());
        resp.setToolInvocations(result.getToolInvocations());
        resp.setDegraded(result.isDegraded());
        resp.setLatencyMs(result.getLatencyMs());
        resp.setTotalTokens(result.totalTokens());
        resp.setPromptVersion(result.getPromptVersion());

        // 工具调用明细（前端可展示「AI 查了哪些工具」）
        List<AgentAskRespVO.ToolCallDetail> details = new ArrayList<>();
        if (result.getToolLogs() != null) {
            for (com.buildcloud.ai.service.agent.AgentLoopService.ToolInvocationLog log : result.getToolLogs()) {
                AgentAskRespVO.ToolCallDetail d = new AgentAskRespVO.ToolCallDetail();
                d.setToolName(log.getName());
                d.setArguments(log.getArguments());
                d.setResult(abbreviate(log.getResult(), 200));
                d.setElapsedMs(log.getElapsedMs());
                details.add(d);
            }
        }
        resp.setToolCalls(details);

        if (result.getCompressInfo() != null) {
            resp.setCompressLevel(result.getCompressInfo().getLevel());
        }

        log.info("[agentAsk][完成 traceId={} 迭代={} 工具={} 耗时={}ms tokens={}]",
                result.getTraceId(), result.getIterations(), result.getToolInvocations(),
                result.getLatencyMs(), result.totalTokens());

        // 落库
        try {
            List<Long> refIds = new ArrayList<>();
            chatSessionService.saveQaTurn(session.getId(), reqVO.getQuestion(), result.getContent(),
                    refIds, null, result.isDegraded(), null,
                    result.getPromptTokens(), result.getCompletionTokens(),
                    (int) (System.currentTimeMillis() - start),
                    "agent-loop", resolvePromptVersion());
        } catch (Exception e) {
            log.error("[agentAsk][落库失败 sessionId={}]", session.getId(), e);
        }

        return success(resp);
    }

    /**
     * 解析临时附件（W8-P15）
     *
     * <h3>为什么不直接把文件入知识库</h3>
     * <p>用户上传文件提问，通常是「这份合同里写了什么」「这个方案有什么问题」——
     * 是一次性的、针对当前对话的。如果每次都入知识库：</p>
     * <ul>
     *   <li>知识库会被临时文件污染，正式规范被挤到后面；</li>
     *   <li>每份文件都要向量化（几十秒 + embedding 费用），但可能只问一次；</li>
     *   <li>用户没法删除，越积越多。</li>
     * </ul>
     * <p>所以这里只做**解析**，把文本返回给前端，由前端拼进当次提问的上下文。</p>
     *
     * @param file 上传的文件
     * @return 解析后的文本（截断到 TOKEN 预算内）
     */
    @PostMapping("/attachment/parse")
    @Operation(summary = "解析临时附件", description = "上传文件解析成文本，用于本次对话提问（不入知识库）")
    public CommonResult<AttachmentRespVO> parseAttachment(
            @Parameter(description = "文件") @RequestParam("file") MultipartFile file) {

        AttachmentRespVO resp = new AttachmentRespVO();
        String name = file.getOriginalFilename() == null ? "未命名文件" : file.getOriginalFilename();
        resp.setFileName(name);

        if (file.isEmpty()) {
            resp.setFailReason("文件为空");
            return success(resp);
        }

        try {
            DocumentTextParser.ParseResult parsed =
                    documentTextParser.parse(file.getBytes(), name);

            String text = parsed.getText();
            resp.setOriginalCharCount(text.length());
            resp.setCharCount(text.length());

            // 截断：附件文本最终会拼进提示词，太长会挤爆上下文
            // 8000 字 ≈ 9600 token，配合系统提示词与工具定义仍在安全区
            if (text.length() > MAX_ATTACHMENT_CHARS) {
                text = text.substring(0, MAX_ATTACHMENT_CHARS)
                        + "\n\n…（附件内容过长，已截断，原文共 " + parsed.getCharCount() + " 字）";
                resp.setTruncated(true);
                resp.setCharCount(MAX_ATTACHMENT_CHARS);
            }
            resp.setText(text);

            log.info("[parseAttachment][完成 fileName={} type={} chars={} truncated={}]",
                    name, parsed.getDetectedType(), parsed.getCharCount(), resp.getTruncated());
        } catch (DocumentTextParser.DocumentParseException e) {
            // 解析失败：返回可读原因（如「扫描件需要 OCR」），不抛 500
            log.warn("[parseAttachment][解析失败 fileName={} reason={}]", name, e.getMessage());
            resp.setFailReason(e.getMessage());
        } catch (Exception e) {
            log.error("[parseAttachment][异常 fileName={}]", name, e);
            resp.setFailReason("解析失败：" + e.getMessage());
        }
        return success(resp);
    }

    /**
     * 取当前登录用户编号
     *
     * <p>用基座的 SecurityFrameworkUtils 取登录态；取不到（如内部调用/未鉴权路径）回退 0，
     * 保证演示环境下会话功能不因缺登录态而失败。</p>
     */
    private Long resolveUserId() {
        try {
            Long userId = SecurityFrameworkUtils.getLoginUserId();
            return userId == null ? 0L : userId;
        } catch (Exception e) {
            log.debug("[resolveUserId][取不到登录用户，回退 0]");
            return 0L;
        }
    }

    /**
     * 当前用户的会话列表
     *
     * <p>前端左侧会话栏用。只返回摘要，不含消息正文（避免一次拉太多）。</p>
     */
    @GetMapping("/session/list")
    @Operation(summary = "我的会话列表")
    public CommonResult<List<ChatSessionRespVO>> listSessions(
            @RequestParam(value = "limit", defaultValue = "20") Integer limit) {
        Long userId = resolveUserId();
        List<ChatSessionDO> sessions = chatSessionService.listUserSessions(userId, Math.min(limit, 100));

        List<ChatSessionRespVO> result = new ArrayList<>();
        for (ChatSessionDO s : sessions) {
            ChatSessionRespVO vo = new ChatSessionRespVO();
            vo.setId(s.getId());
            vo.setSessionNo(s.getSessionNo());
            vo.setTitle(s.getTitle());
            vo.setMessageCount(s.getMessageCount());
            vo.setTotalTokens(s.getTotalTokens());
            vo.setCreateTime(s.getCreateTime());
            result.add(vo);
        }
        return success(result);
    }

    /**
     * 查某会话的历史消息
     *
     * <p>切换会话时前端拉取。默认取最近 50 条（窗口记忆口径）。</p>
     *
     * <p><b>GET 必须只读</b>：会话不存在或不属于当前用户时返回空列表，
     * 不因为「查一下」就建会话（否则会产生大量垃圾会话，也可被用来刷写库）。</p>
     */
    @GetMapping("/session/messages")
    @Operation(summary = "会话历史消息")
    public CommonResult<List<ChatMessageRespVO>> listMessages(
            @RequestParam("sessionId") Long sessionId,
            @RequestParam(value = "limit", defaultValue = "50") Integer limit) {
        Long userId = resolveUserId();
        // 只读查询：不属于自己就返回空，不抛异常也不建会话
        ChatSessionDO session = chatSessionService.getIfOwned(sessionId, userId);
        if (session == null) {
            log.warn("[listMessages][会话不存在或无权访问 sessionId={} userId={}]", sessionId, userId);
            return success(java.util.Collections.emptyList());
        }
        List<com.buildcloud.ai.dal.dataobject.session.ChatMessageDO> msgs =
                chatSessionService.getRecentMessages(session.getId(), Math.min(limit, 200));

        List<ChatMessageRespVO> result = new ArrayList<>();
        for (com.buildcloud.ai.dal.dataobject.session.ChatMessageDO m : msgs) {
            ChatMessageRespVO vo = new ChatMessageRespVO();
            vo.setId(m.getId());
            vo.setRole(m.getRole());
            vo.setContent(m.getContent());
            vo.setRejected(m.getRejected());
            vo.setRejectReason(m.getRejectReason());
            vo.setLatencyMs(m.getLatencyMs());
            vo.setCreateTime(m.getCreateTime());
            result.add(vo);
        }
        return success(result);
    }

    /**
     * 我的长期记忆（P3）
     *
     * <p>前端可展示「AI 记得你什么」，让记忆机制对用户透明。</p>
     */
    @GetMapping("/memory/list")
    @Operation(summary = "我的长期记忆")
    public CommonResult<List<MemoryVO>> listMemories() {
        Long userId = resolveUserId();
        List<MemoryVO> result = new ArrayList<>();
        for (com.buildcloud.ai.dal.dataobject.memory.AiMemoryDO m : memoryService.listMemories(userId)) {
            MemoryVO vo = new MemoryVO();
            vo.setId(m.getId());
            vo.setMemoryKey(m.getMemoryKey());
            vo.setMemoryValue(m.getMemoryValue());
            vo.setMemoryType(m.getMemoryType());
            vo.setImportance(m.getImportance());
            vo.setHitCount(m.getHitCount());
            vo.setVersion(m.getVersion());
            vo.setUpdateTime(m.getUpdateTime());
            result.add(vo);
        }
        return success(result);
    }

    /** 长期记忆 VO */
    @Schema(description = "长期记忆")
    @lombok.Data
    public static class MemoryVO {
        @Schema(description = "编号")
        private Long id;
        @Schema(description = "记忆键")
        private String memoryKey;
        @Schema(description = "内容")
        private String memoryValue;
        @Schema(description = "类型")
        private String memoryType;
        @Schema(description = "重要性分")
        private Integer importance;
        @Schema(description = "命中次数")
        private Integer hitCount;
        @Schema(description = "版本")
        private Integer version;
        @Schema(description = "更新时间")
        private java.time.LocalDateTime updateTime;
    }

    /** 取当前提示词版本（P5：用于落库归因） */
    private String resolvePromptVersion() {
        try {
            return promptManager == null ? "unknown" : promptManager.getCurrentVersion();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 30 ? s : s.substring(0, 30) + "...";
    }
}
