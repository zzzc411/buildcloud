-- =============================================================================
-- 筑云 BuildCloud — AI 长期记忆表（W8-P12，P3）
--
-- 设计背景：
--   短期记忆（最近几轮原文）放 Redis，TTL 30 分钟；
--   长期记忆（跨会话的事实/结论）必须持久化、可审计、可打分淘汰，放 MySQL。
--
-- 为什么单独一张表而不是塞进 bc_ai_chat_message：
--   ① 记忆的粒度不是「一条消息」，而是「从对话里提炼出的事实」；
--      一条消息可能产出 0~N 条事实，一条事实也可能跨消息被反复印证。
--   ② 记忆有生命周期（打分、淘汰、冲突覆盖），与消息的「只追加」语义不同；
--      混在一张表里会让「消息表」承担两种职责。
--
-- 可重复执行（IF NOT EXISTS）。
-- =============================================================================

CREATE TABLE IF NOT EXISTS bc_ai_memory (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '编号',
    -- 记忆归属
    user_id         BIGINT       NOT NULL COMMENT '所属用户',
    -- 会话来源：同一个用户跨会话共享记忆，但记下来源方便追溯
    source_session_id BIGINT     DEFAULT NULL COMMENT '产生该记忆的会话编号',

    -- 记忆键：同一 (user_id, memory_key) 视为「同一个事实」，后写覆盖前写
    -- 例：key='user.name'，value='张工'；key='project.8001.stock_pref'，value='关注1号库'
    -- 为什么用业务键而不是自增 id 去重：用户后来改口时，要能「找到旧的那条并覆盖」
    memory_key      VARCHAR(128) NOT NULL COMMENT '记忆键（业务唯一标识，同键覆盖）',
    memory_value    TEXT         NOT NULL COMMENT '记忆内容',

    -- 记忆类型：影响打分与淘汰策略
    -- fact=客观事实（项目ID、库存数字） / preference=用户偏好 / conclusion=结论
    memory_type     VARCHAR(32)  NOT NULL DEFAULT 'fact' COMMENT '类型：fact/preference/conclusion',

    -- 重要性打分（P3 核心）：规则分 + LLM 分，范围 0~100
    -- 淘汰时按此分从低到高砍，保证「记得住的都是重要的」
    importance      INT          NOT NULL DEFAULT 50 COMMENT '重要性打分 0~100',
    rule_score      INT          NOT NULL DEFAULT 50 COMMENT '规则打分（便宜，先算）',
    llm_score       INT          DEFAULT NULL COMMENT 'LLM 打分（贵，只对边界样本调用）',

    -- 命中统计：被召回一次 +1，用于「越常用越不容易被淘汰」
    hit_count       INT          NOT NULL DEFAULT 0 COMMENT '被召回次数',
    last_hit_time   DATETIME     DEFAULT NULL COMMENT '最近一次被召回时间',

    -- 版本：同键覆盖时递增，便于追溯「用户改口历史」
    version         INT          NOT NULL DEFAULT 1 COMMENT '版本号（同键覆盖时 +1）',

    -- BaseDO 六字段
    tenant_id       BIGINT       NOT NULL DEFAULT 0 COMMENT '租户编号',
    creator         VARCHAR(64)  DEFAULT '' COMMENT '创建者',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updater         VARCHAR(64)  DEFAULT '' COMMENT '更新者',
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted         BIT(1)       NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (id),
    -- 查询路径：按用户取记忆并按重要性排序（淘汰与召回都走这条）
    KEY idx_ai_memory_user (user_id, importance DESC, update_time DESC),
    -- 同键去重：不做唯一索引（ADR-004 A 类：逻辑删除下唯一索引会让「删了再建」不可用），
    -- 由 Service 层按 (user_id, memory_key, deleted=0) 查后再决定 insert / update
    KEY idx_ai_memory_key (user_id, memory_key),
    KEY idx_ai_memory_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'AI 长期记忆';
