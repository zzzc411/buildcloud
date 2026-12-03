package com.buildcloud.ai.service.memory;

import com.buildcloud.ai.dal.dataobject.memory.AiMemoryDO;
import com.buildcloud.ai.dal.mysql.memory.AiMemoryMapper;
import com.buildcloud.ai.service.session.ChatSessionService;
import com.buildcloud.ai.dal.dataobject.session.ChatMessageDO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 记忆服务（W8-P12，P3）
 *
 * <h3>三层记忆</h3>
 * <table border="1">
 *   <tr><th>层</th><th>存哪</th><th>内容</th><th>生命周期</th></tr>
 *   <tr><td>短期</td><td>Redis</td><td>最近 N 轮原始消息</td><td>TTL 30 分钟，会话结束即失效</td></tr>
 *   <tr><td>长期</td><td>MySQL</td><td>提炼出的事实/偏好（带重要性分）</td><td>永久，按分会淘汰</td></tr>
 *   <tr><td>上下文</td><td>内存</td><td>每次请求临时拼装的 prompt</td><td>请求结束丢弃</td></tr>
 * </table>
 *
 * <h3>为什么短期记忆要放 Redis</h3>
 * <p>Redis 的 TTL 天然表达「会话进行中才有效」的语义，且读写比 MySQL 快一个量级——
 * 每轮对话都要读一次短期记忆，放 MySQL 会成为热点。MySQL 里已经有全量消息（P2），
 * 所以 Redis 只是**缓存 + 窗口裁剪**，miss 了可以从 MySQL 回填。</p>
 *
 * <h3>冲突控制</h3>
 * <p>同一 {@code (userId, memoryKey)} 只保留一条活跃记忆：新值覆盖旧值，version +1。
 * 这解决「用户改口后两条矛盾记忆同时被召回」的问题。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class MemoryService {

    /** 短期记忆缓存前缀 */
    private static final String SHORT_TERM_KEY = "ai:mem:short:";
    /** 短期记忆 TTL */
    private static final Duration SHORT_TERM_TTL = Duration.ofMinutes(30);
    /** 短期记忆保留轮数（1 轮 = user + assistant） */
    private static final int SHORT_TERM_TURNS = 6;

    /** 长期记忆每用户最多保留条数（超过则淘汰低分） */
    private static final int MAX_LONG_TERM = 200;
    /** 召回时最多取多少条长期记忆 */
    private static final int RECALL_LIMIT = 10;

    private final AiMemoryMapper memoryMapper;
    private final ChatSessionService chatSessionService;
    private final MemoryScorer scorer;
    private final StringRedisTemplate redisTemplate;

    public MemoryService(AiMemoryMapper memoryMapper, ChatSessionService chatSessionService,
                         MemoryScorer scorer, StringRedisTemplate redisTemplate) {
        this.memoryMapper = memoryMapper;
        this.chatSessionService = chatSessionService;
        this.scorer = scorer;
        this.redisTemplate = redisTemplate;
    }

    // ==================================================== 短期记忆（Redis）

    /**
     * 缓存一轮对话到短期记忆
     *
     * <p>存的是「原始消息」而非摘要——短期记忆要保证精度（模型能看懂上下文细节），
     * 摘要是长期记忆中才会发生的事（P4）。</p>
     */
    public void cacheShortTerm(Long sessionId, String userQuestion, String assistantAnswer) {
        try {
            String key = SHORT_TERM_KEY + sessionId;
            // 用 List 结构追加，rightPush 保证顺序；过期时间每次刷新
            redisTemplate.opsForList().rightPush(key, "user\u0001" + userQuestion);
            redisTemplate.opsForList().rightPush(key, "assistant\u0001" + assistantAnswer);
            // 只保留最近 N 轮（每轮 2 条）
            redisTemplate.opsForList().trim(key, -(SHORT_TERM_TURNS * 2L), -1);
            // 角色对齐：trim 后若首条是 assistant（说明写入曾中断过），弹掉它，
            // 保证窗口以 user 开头——否则模型会看到「连续两个 assistant」的角色错乱
            String first = redisTemplate.opsForList().index(key, 0);
            if (first != null && first.startsWith("assistant")) {
                redisTemplate.opsForList().leftPop(key);
            }
            redisTemplate.expire(key, SHORT_TERM_TTL);
        } catch (Exception e) {
            // 缓存失败不影响主流程：MySQL 里有全量消息，可回填
            log.warn("[cacheShortTerm][Redis 写入失败 sessionId={}]", sessionId, e);
        }
    }

    /**
     * 取短期记忆
     *
     * <p>Redis 命中直接用；未命中从 MySQL 回填（保证多实例部署或 Redis 重启后不丢上下文）。</p>
     */
    public List<ChatMessageDO> getShortTerm(Long sessionId) {
        try {
            String key = SHORT_TERM_KEY + sessionId;
            List<String> raw = redisTemplate.opsForList().range(key, 0, -1);
            if (raw != null && !raw.isEmpty()) {
                List<ChatMessageDO> result = new ArrayList<>(raw.size());
                for (String item : raw) {
                    int sep = item.indexOf('\u0001');
                    if (sep <= 0) {
                        continue;
                    }
                    ChatMessageDO m = new ChatMessageDO();
                    m.setRole(item.substring(0, sep));
                    m.setContent(item.substring(sep + 1));
                    result.add(m);
                }
                return result;
            }
        } catch (Exception e) {
            log.warn("[getShortTerm][Redis 读取失败，回源 MySQL sessionId={}]", sessionId, e);
        }
        // 回源：从 MySQL 取最近 N 轮
        List<ChatMessageDO> fromDb = chatSessionService.getRecentMessages(sessionId, SHORT_TERM_TURNS * 2);
        // 回填 Redis：批量写 + expire 只调一次（避免 N+1 Redis 往返）
        if (!fromDb.isEmpty()) {
            try {
                String key = SHORT_TERM_KEY + sessionId;
                List<String> serialized = new ArrayList<>(fromDb.size());
                for (ChatMessageDO m : fromDb) {
                    serialized.add(m.getRole() + "\u0001" + m.getContent());
                }
                redisTemplate.opsForList().rightPushAll(key, serialized);
                redisTemplate.expire(key, SHORT_TERM_TTL);
            } catch (Exception e) {
                // 回填失败不重试：下次请求会再次回源
                log.warn("[getShortTerm][回填 Redis 失败 sessionId={}]", sessionId, e);
            }
        }
        return fromDb;
    }

    /** 清空某会话的短期记忆（会话删除时调用） */
    public void clearShortTerm(Long sessionId) {
        try {
            redisTemplate.delete(SHORT_TERM_KEY + sessionId);
        } catch (Exception e) {
            log.warn("[clearShortTerm][失败 sessionId={}]", sessionId, e);
        }
    }

    // ==================================================== 长期记忆（MySQL）

    /**
     * 记住一条事实
     *
     * <p>同键覆盖（冲突控制）：已有同 key 记录时更新并 version+1，而不是新增一条。</p>
     *
     * @param userId        用户编号
     * @param sessionId     来源会话
     * @param key           记忆键（如 user.name）
     * @param value         记忆内容
     * @param type          fact / preference / conclusion
     */
    @Transactional(rollbackFor = Exception.class)
    public AiMemoryDO remember(Long userId, Long sessionId, String key, String value, String type) {
        MemoryScorer.ScoreResult score = scorer.score(key, value, type);
        log.info("[remember][userId={} key={} type={} importance={} ({})]",
                userId, key, type, score.importance, score.reason);

        AiMemoryDO existing = memoryMapper.selectByUserAndKey(userId, key);
        if (existing != null) {
            // 冲突控制：覆盖旧值 + 版本递增
            // 记录旧值：用户改口后要能追溯（也是排查「AI 记错了」的依据）
            log.info("[remember][覆盖旧值 key={} version={} old={} new={}]",
                    key, existing.getVersion(), abbreviate(existing.getMemoryValue()), abbreviate(value));
            existing.setMemoryValue(value);
            existing.setMemoryType(type);
            existing.setImportance(score.importance);
            existing.setRuleScore(score.ruleScore);
            existing.setLlmScore(score.llmScore);
            existing.setVersion(existing.getVersion() == null ? 2 : existing.getVersion() + 1);
            memoryMapper.updateById(existing);
            return existing;
        }

        AiMemoryDO memory = AiMemoryDO.builder()
                .userId(userId)
                .sourceSessionId(sessionId)
                .memoryKey(key)
                .memoryValue(value)
                .memoryType(type)
                .importance(score.importance)
                .ruleScore(score.ruleScore)
                .llmScore(score.llmScore)
                .hitCount(0)
                .version(1)
                .build();
        memoryMapper.insert(memory);

        // 遗忘：超过上限就淘汰低分的
        evictIfNeeded(userId);
        return memory;
    }

    /**
     * 召回长期记忆（拼进上下文）
     *
     * <p>按重要性降序取前 N 条。命中次数只在**有实际使用时**累加，
     * 这里不做逐条 increment（每轮 10 次 UPDATE 是明显的写放大），
     * 改为由 {@link #touchMemories} 在问答完成后批量更新。</p>
     */
    public List<AiMemoryDO> recall(Long userId) {
        return memoryMapper.selectTopByUserId(userId, RECALL_LIMIT);
    }

    /**
     * 批量累加记忆命中（问答结束后调用）
     *
     * <p>一次 UPDATE ... WHERE id IN (...)，而不是 N 次单条 UPDATE。</p>
     */
    public void touchMemories(List<AiMemoryDO> memories) {
        if (memories == null || memories.isEmpty()) {
            return;
        }
        try {
            List<Long> ids = new ArrayList<>(memories.size());
            for (AiMemoryDO m : memories) {
                ids.add(m.getId());
            }
            memoryMapper.incrementHitBatch(ids);
        } catch (Exception e) {
            log.warn("[touchMemories][批量累加命中失败 size={}]", memories.size(), e);
        }
    }

    /**
     * 把长期记忆渲染成提示词片段
     *
     * <p>为空时不产出任何内容（不占 token）。</p>
     */
    public String renderMemoryPrompt(Long userId) {
        List<AiMemoryDO> memories = recall(userId);
        if (memories.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n[已知的用户信息与偏好]\n");
        for (AiMemoryDO m : memories) {
            sb.append("- ").append(m.getMemoryValue()).append("\n");
        }
        sb.append("（以上为历史对话中积累的信息，若与用户当前说法冲突，以当前说法为准）\n");
        // 命中统计延迟到问答结束，避免渲染阶段产生写放大
        touchMemories(memories);
        return sb.toString();
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 20 ? s : s.substring(0, 20) + "...");
    }

    /**
     * 遗忘机制：超过上限时按「重要性低 + 命中少 + 久未更新」淘汰
     *
     * <p><b>为什么这里不加 {@code @Transactional}</b>：本方法由 {@link #remember} 内部通过
     * {@code this} 调用，Spring AOP 代理不生效——加了注解也不会开新事务，反而会让人误以为
     * 它有独立事务。淘汰是「尽力而为」的操作：失败不该回滚已经成功的记忆写入，
     * 所以这里自己 try-catch 兜住，让它运行在调用方的事务里（同生同灭也可接受，
     * 因为失败已经被吞掉不会污染事务）。</p>
     */
    public void evictIfNeeded(Long userId) {
        try {
            Long total = memoryMapper.selectCount(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiMemoryDO>()
                            .eq(AiMemoryDO::getUserId, userId));
            if (total == null || total <= MAX_LONG_TERM) {
                return;
            }
            int toEvict = (int) (total - MAX_LONG_TERM);
            int evicted = memoryMapper.evictLowest(userId, toEvict);
            log.info("[evict][userId={} 淘汰 {} 条低分记忆]", userId, evicted);
        } catch (Exception e) {
            log.warn("[evict][淘汰失败 userId={}]", userId, e);
        }
    }

    /** 查用户全部记忆（前端展示/调试用） */
    public List<AiMemoryDO> listMemories(Long userId) {
        return memoryMapper.selectTopByUserId(userId, MAX_LONG_TERM);
    }
}
