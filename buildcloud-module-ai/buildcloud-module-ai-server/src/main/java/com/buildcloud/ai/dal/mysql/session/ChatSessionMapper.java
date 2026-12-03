package com.buildcloud.ai.dal.mysql.session;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import com.buildcloud.ai.dal.dataobject.session.ChatSessionDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * AI 会话 Mapper（W8-P12，P2）
 *
 * @author buildcloud
 */
@Mapper
public interface ChatSessionMapper extends BaseMapperX<ChatSessionDO> {

    /**
     * 查用户最近的会话列表
     *
     * <p>按创建时间倒序，前端左侧会话列表用。</p>
     */
    default List<ChatSessionDO> selectListByUserId(Long userId, int limit) {
        return selectList(new LambdaQueryWrapperX<ChatSessionDO>()
                .eq(ChatSessionDO::getUserId, userId)
                .orderByDesc(ChatSessionDO::getId)
                .last("LIMIT " + limit));
    }

    /** 按会话编号查（对外接口用编号而非自增 id） */
    default ChatSessionDO selectBySessionNo(String sessionNo) {
        return selectOne(ChatSessionDO::getSessionNo, sessionNo);
    }

    /**
     * 原子自增会话计数
     *
     * <p><b>为什么用 SQL 自增而不是「查出来 +1 再 update」</b>：
     * 读-改-写三步在并发下会丢失更新（两个请求都读到 5，都写 6，实际应为 7）。
     * 用 {@code SET x = x + 1} 让数据库保证原子性。</p>
     *
     * @param sessionId   会话编号
     * @param addTokens   本次新增 token（消息计数固定 +1）
     */
    @Update("UPDATE bc_ai_chat_session SET message_count = message_count + 1, "
            + "total_tokens = total_tokens + #{addTokens}, update_time = NOW() "
            + "WHERE id = #{sessionId} AND deleted = 0")
    int incrementCounters(@Param("sessionId") Long sessionId, @Param("addTokens") int addTokens);
}
