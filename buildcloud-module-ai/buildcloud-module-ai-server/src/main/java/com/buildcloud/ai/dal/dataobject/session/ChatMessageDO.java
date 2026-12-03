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

import java.math.BigDecimal;

/**
 * AI 对话消息 DO（W8-P12，P2）
 *
 * <p>表 {@code bc_ai_chat_message}。一条消息 = 用户一个问题或助手一次回答。</p>
 *
 * <p>字段设计要点（表已建好，这里是对应关系）：</p>
 * <ul>
 *   <li>{@code refChunkIds}：JSON 数组字符串，存引用的 chunk id——不复制原文，
 *       避免重复存储，且 chunk 重解析后能追到最新版本；</li>
 *   <li>{@code rejected} + {@code rejectReason}：拒答统计与阈值调参的依据；</li>
 *   <li>{@code topScore}：最高检索相关度，用于观察检索质量趋势；</li>
 *   <li>token 三件套：成本核算的最小粒度。</li>
 * </ul>
 *
 * @author buildcloud
 */
@TableName("bc_ai_chat_message")
@KeySequence("bc_ai_chat_message_seq")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatMessageDO extends TenantBaseDO {

    @TableId
    private Long id;

    /** 所属会话 */
    private Long sessionId;

    /** 角色：user / assistant */
    private String role;

    /** 消息正文 */
    private String content;

    /** 引用的 chunk id 列表（JSON 数组字符串） */
    private String refChunkIds;

    /** 最高检索相关度（0~1） */
    private BigDecimal topScore;

    /** 是否拒答 */
    private Boolean rejected;

    /** 拒答原因 */
    private String rejectReason;

    /** 提示词 token 数 */
    private Integer promptTokens;

    /** 生成 token 数 */
    private Integer completionTokens;

    /** 端到端耗时（毫秒） */
    private Integer latencyMs;

    /** 本次使用的 chat 模型 */
    private String llmModel;

    /** 产生该回答时的系统提示词版本（P5，用于 A/B 归因） */
    private String promptVersion;
}
