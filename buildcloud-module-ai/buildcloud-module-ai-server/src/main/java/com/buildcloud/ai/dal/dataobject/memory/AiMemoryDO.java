package com.buildcloud.ai.dal.dataobject.memory;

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

import java.time.LocalDateTime;

/**
 * AI 长期记忆 DO（W8-P12，P3）
 *
 * <p>表 {@code bc_ai_memory}（见 {@code sql/buildcloud/21-ai-memory.sql}）。</p>
 *
 * <h3>为什么要「记忆键」而不是自由文本</h3>
 * <p>用户后来改口（"我姓张"→"我姓李"）时，系统要能**找到旧的那条并覆盖**，而不是
 * 堆两条互相矛盾的记忆在上下文里让模型猜。所以记忆必须有稳定的业务键
 * （如 {@code user.name}），同键覆盖 + 版本号递增留下改口历史。</p>
 *
 * @author buildcloud
 */
@TableName("bc_ai_memory")
@KeySequence("bc_ai_memory_seq")
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiMemoryDO extends TenantBaseDO {

    @TableId
    private Long id;

    /** 所属用户 */
    private Long userId;

    /** 产生该记忆的会话编号 */
    private Long sourceSessionId;

    /** 记忆键（业务唯一标识，同键覆盖） */
    private String memoryKey;

    /** 记忆内容 */
    private String memoryValue;

    /** 类型：fact / preference / conclusion */
    private String memoryType;

    /** 重要性打分 0~100（综合分，淘汰依据） */
    private Integer importance;

    /** 规则打分 */
    private Integer ruleScore;

    /** LLM 打分（未调用时为 null） */
    private Integer llmScore;

    /** 被召回次数 */
    private Integer hitCount;

    /** 最近一次被召回时间 */
    private LocalDateTime lastHitTime;

    /** 版本号（同键覆盖时 +1） */
    private Integer version;
}
