package com.buildcloud.ai.service.session;

import com.buildcloud.ai.dal.dataobject.session.ChatMessageDO;
import com.buildcloud.ai.dal.dataobject.session.ChatSessionDO;
import com.buildcloud.ai.dal.mysql.session.ChatMessageMapper;
import com.buildcloud.ai.dal.mysql.session.ChatSessionMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;

/**
 * AI 会话与消息服务（W8-P12，P2）
 *
 * <h3>职责边界</h3>
 * <p>本类只管**持久化**：会话的创建、消息的落库、按窗口读取历史。
 * 不做「记忆压缩/打分/遗忘」——那些属 P3 的 {@code MemoryService}。
 *
 * <p>为什么拆开：持久化是「数据正确性」问题（要事务、要幂等），
 * 记忆策略是「上下文管理」问题（要调参、要实验）。混在一起会导致
 * 改记忆策略时碰坏落库逻辑。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class ChatSessionService {

    /** 消息正文最大长度（防异常长文本撑爆表） */
    private static final int MAX_CONTENT_LENGTH = 20000;

    @Resource
    private ChatSessionMapper sessionMapper;

    @Resource
    private ChatMessageMapper messageMapper;

    @Resource
    private ObjectMapper objectMapper;

    /**
     * 创建会话
     *
     * @param userId 所属用户
     * @param title  标题（取首条问题前 N 字）
     * @return 会话
     */
    @Transactional(rollbackFor = Exception.class)
    public ChatSessionDO createSession(Long userId, String title) {
        ChatSessionDO session = ChatSessionDO.builder()
                .sessionNo("SES-" + System.currentTimeMillis())
                .title(truncate(title, 255))
                .userId(userId)
                .scopeCategory("")
                .messageCount(0)
                .totalTokens(0)
                .build();
        sessionMapper.insert(session);
        log.info("[createSession][创建会话 sessionNo={} userId={}]", session.getSessionNo(), userId);
        return session;
    }

    /**
     * 获取或创建会话
     *
     * <p>前端首轮提问时 sessionId 为空，这里自动建一个。</p>
     *
     * <p><b>安全边界</b>：传入的 sessionId 不属于该用户时，**不返回别人的会话**，
     * 也不静默新建（否则攻击者可批量枚举 sessionId 制造垃圾数据）——
     * 这里直接回到「新建会话」分支，但调用方需要知道这一点，
     * 需要严格校验的场景请用 {@link #getOwnedOrThrow(Long, Long)}。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public ChatSessionDO getOrCreate(Long sessionId, Long userId, String question) {
        if (sessionId != null) {
            ChatSessionDO existing = sessionMapper.selectById(sessionId);
            if (existing != null && existing.getUserId().equals(userId)) {
                return existing;
            }
            log.warn("[getOrCreate][会话不存在或不属于该用户，将新建 sessionId={} userId={}]",
                    sessionId, userId);
        }
        return createSession(userId, question);
    }

    /**
     * 取会话并校验归属，越权直接抛异常
     *
     * <p>用于「查历史消息」这类**必须确认有权限**的场景：会话不存在或属于别人时抛
     * {@link IllegalArgumentException}，由调用方转成业务错误码返回前端。</p>
     *
     * @throws IllegalArgumentException 会话不存在或不属于该用户
     */
    public ChatSessionDO getOwnedOrThrow(Long sessionId, Long userId) {
        ChatSessionDO session = sessionMapper.selectById(sessionId);
        // 不区分「不存在」与「无权」，避免泄露会话是否存在（枚举防护）
        if (session == null || !session.getUserId().equals(userId)) {
            throw new IllegalArgumentException("会话不存在或无权访问：" + sessionId);
        }
        return session;
    }

    /**
     * 只读查询会话（不做任何写操作）
     *
     * <p>GET 类接口专用：查不到返回 null，绝不因为查询而建会话。</p>
     */
    public ChatSessionDO getIfOwned(Long sessionId, Long userId) {
        if (sessionId == null) {
            return null;
        }
        ChatSessionDO session = sessionMapper.selectById(sessionId);
        if (session == null || !session.getUserId().equals(userId)) {
            return null;
        }
        return session;
    }

    /**
     * 保存一轮问答（用户问题 + 助手回答）
     *
     * <p><b>为什么必须合成一个方法</b>：两次独立的 {@code saveMessage} 各带自己的事务，
     * 如果用户消息写成功、回答写失败，会留下「有问题没答案」的孤儿消息。
     * 合成一个 {@code @Transactional} 方法后，要么两条都在，要么都不在。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveQaTurn(Long sessionId, String question, String answer,
                           List<Long> refChunkIds, Double topScore, Boolean rejected,
                           String rejectReason, Integer promptTokens, Integer completionTokens,
                           Integer latencyMs, String llmModel, String promptVersion) {
        saveMessage(sessionId, "user", question, null, null, false, null, 0, 0, 0, null, promptVersion);
        saveMessage(sessionId, "assistant", answer, refChunkIds, topScore,
                rejected, rejectReason, promptTokens, completionTokens, latencyMs, llmModel, promptVersion);
    }

    /**
     * 保存一条消息
     *
     * @param sessionId       会话编号
     * @param role            user / assistant
     * @param content         正文
     * @param refChunkIds     引用的 chunk id 列表（可空）
     * @param topScore        最高检索相关度（可空）
     * @param rejected        是否拒答
     * @param rejectReason    拒答原因
     * @param promptTokens    提示词 token
     * @param completionTokens 生成 token
     * @param latencyMs       耗时
     * @param llmModel        模型名
     * @return 保存后的消息
     */
    @Transactional(rollbackFor = Exception.class)
    public ChatMessageDO saveMessage(Long sessionId, String role, String content,
                                     List<Long> refChunkIds, Double topScore, Boolean rejected,
                                     String rejectReason, Integer promptTokens,
                                     Integer completionTokens, Integer latencyMs, String llmModel,
                                     String promptVersion) {
        ChatMessageDO msg = ChatMessageDO.builder()
                .sessionId(sessionId)
                .role(role)
                .content(truncate(content, MAX_CONTENT_LENGTH))
                .refChunkIds(toJson(refChunkIds))
                .topScore(topScore == null ? null : BigDecimal.valueOf(topScore))
                .rejected(rejected == null ? false : rejected)
                .rejectReason(truncate(rejectReason, 255))
                .promptTokens(promptTokens == null ? 0 : promptTokens)
                .completionTokens(completionTokens == null ? 0 : completionTokens)
                .latencyMs(latencyMs == null ? 0 : latencyMs)
                .llmModel(truncate(llmModel, 64))
                .promptVersion(truncate(promptVersion, 16))
                .build();
        messageMapper.insert(msg);

        // 会话计数用**原子 SQL 自增**，避免「读-改-写」在并发下丢失更新
        int addTokens = (promptTokens == null ? 0 : promptTokens)
                + (completionTokens == null ? 0 : completionTokens);
        sessionMapper.incrementCounters(sessionId, addTokens);
        return msg;
    }

    /**
     * 取会话的最近 N 条消息（窗口记忆）
     *
     * @param sessionId 会话编号
     * @param limit     保留条数
     * @return 按时间正序的消息列表
     */
    public List<ChatMessageDO> getRecentMessages(Long sessionId, int limit) {
        return messageMapper.selectListBySessionId(sessionId, limit);
    }

    /** 查用户会话列表 */
    public List<ChatSessionDO> listUserSessions(Long userId, int limit) {
        return sessionMapper.selectListByUserId(userId, limit);
    }

    /** 按会话编号查 */
    public ChatSessionDO getBySessionNo(String sessionNo) {
        return sessionMapper.selectBySessionNo(sessionNo);
    }

    // ============================================================ 辅助

    private String toJson(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ids);
        } catch (Exception e) {
            log.warn("[toJson][序列化 chunkIds 失败]", e);
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
