package com.buildcloud.ai.dal.dataobject.session;

import cn.iocoder.yudao.framework.tenant.core.db.TenantBaseDO;
import com.baomidou.mybatisplus.annotation.KeySequence;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * AI 对话会话 DO（W8-P12，P2）
 *
 * <p>表 {@code bc_ai_chat_session}（见 {@code sql/buildcloud/17-ai-mysql.sql}）。
 * 一个会话 = 一组连续对话，消息存在 {@link ChatMessageDO}。</p>
 *
 * <p>继承 {@link TenantBaseDO}（AGENTS R-8）：表含 tenant_id，基座多租户插件只对该基类子类
 * 自动追加 tenant_id 条件。</p>
 *
 * @author buildcloud
 */
@TableName("bc_ai_chat_session")
@KeySequence("bc_ai_chat_session_seq")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatSessionDO extends TenantBaseDO {

    @TableId
    private Long id;

    /** 会话编号（对外展示，不用自增 id） */
    private String sessionNo;

    /** 会话标题（取首条问题前 N 字） */
    private String title;

    /** 所属用户（会话按用户隔离） */
    private Long userId;

    /** 检索范围分类（逗号分隔，空=全库） */
    private String scopeCategory;

    /** 消息条数（冗余计数，避免每次 COUNT） */
    private Integer messageCount;

    /** 累计消耗 token */
    private Integer totalTokens;
}
