package com.buildcloud.ai.dal.mysql.session;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import com.buildcloud.ai.dal.dataobject.session.ChatMessageDO;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * AI 消息 Mapper（W8-P12，P2）
 *
 * @author buildcloud
 */
@Mapper
public interface ChatMessageMapper extends BaseMapperX<ChatMessageDO> {

    /**
     * 查某会话的消息（按时间正序）
     *
     * @param sessionId 会话编号
     * @param limit     最多取多少条（**从最新往前取 N 条再正序**，避免长会话全量加载）
     */
    default List<ChatMessageDO> selectListBySessionId(Long sessionId, int limit) {
        // 先按 id 倒序取最近 N 条，再反转成时间正序——这是「窗口记忆」的取数方式
        List<ChatMessageDO> recent = selectList(new LambdaQueryWrapperX<ChatMessageDO>()
                .eq(ChatMessageDO::getSessionId, sessionId)
                .orderByDesc(ChatMessageDO::getId)
                .last("LIMIT " + limit));
        // 反转成时间正序（模型需要按对话顺序读）
        java.util.Collections.reverse(recent);
        return recent;
    }

    /** 查某会话全部消息（导出/统计用，注意大数据量） */
    default List<ChatMessageDO> selectListBySessionId(Long sessionId) {
        return selectList(new LambdaQueryWrapperX<ChatMessageDO>()
                .eq(ChatMessageDO::getSessionId, sessionId)
                .orderByAsc(ChatMessageDO::getId));
    }
}
