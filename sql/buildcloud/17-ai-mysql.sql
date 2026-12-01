-- =============================================================================
-- 筑云 BuildCloud — AI 域建表（MySQL 侧）
--
-- 对应 spec §5.5：bc_ai_doc / bc_ai_chat_session / bc_ai_chat_message
-- 向量与分块在 PostgreSQL（见 16-ai-pgvector.sql），本脚本只管**结构化数据**。
--
-- 为什么结构化数据放 MySQL：
--   ① 与其它域一致（BaseDO 六字段、租户插件、逻辑删除、代码生成器都按 MySQL 走）；
--   ② 会话/消息是高频读写的小行，MySQL 的索引与事务更合适；
--   ③ PG 侧只承担「向量 + 分块」这一件事，职责更窄、迁移成本更低。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- bc_ai_doc：知识库文档
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bc_ai_doc (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '编号',
    -- 文档在知识库内的唯一标识（对外展示，不用自增 id）
    doc_no          VARCHAR(64)  NOT NULL COMMENT '文档编号（DOC-年月日-6位随机）',
    name            VARCHAR(255) NOT NULL COMMENT '文档名称（用户上传时的原始文件名）',
    -- 文件存储：复用基座 FileApi（MinIO），只存 URL 不存内容
    file_url        VARCHAR(512) NOT NULL COMMENT '文件 URL（MinIO）',
    file_size       BIGINT       NOT NULL DEFAULT 0 COMMENT '文件字节数',
    file_type       VARCHAR(32)  NOT NULL COMMENT '文件类型：pdf/docx/txt/md',
    -- 解析状态机：0 待解析 / 1 解析中 / 2 成功 / 3 失败
    -- 为什么要有「解析中」：解析+向量化可能要几十秒（大文档），前端要能轮询进度
    parse_status    TINYINT      NOT NULL DEFAULT 0 COMMENT '解析状态：0待解析 1解析中 2成功 3失败',
    parse_error     VARCHAR(1024) DEFAULT NULL COMMENT '失败原因（便于用户自助排查格式问题）',
    -- 分块与向量统计：解析完成后回填，用于「chunk 数 == 文档状态里的分块数」的验收断言
    chunk_count     INTEGER      NOT NULL DEFAULT 0 COMMENT '分块总数',
    -- 该文档用了哪个 embedding 模型/维度：换模型后可识别哪些文档需要重建向量
    embedding_model VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '向量化所用模型名',
    embedding_dim   INTEGER      NOT NULL DEFAULT 0 COMMENT '向量维度',
    -- 业务分组（可按项目/分类挂文档，一期只做简单标签，不做权限树）
    category        VARCHAR(64)  NOT NULL DEFAULT 'general' COMMENT '文档分类：general/spec/policy/contract',
    remark          VARCHAR(512) DEFAULT NULL COMMENT '备注',
    -- BaseDO 六字段
    tenant_id       BIGINT       NOT NULL DEFAULT 0 COMMENT '租户编号',
    creator         VARCHAR(64)  DEFAULT '' COMMENT '创建者',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updater         VARCHAR(64)  DEFAULT '' COMMENT '更新者',
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted         BIT(1)       NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (id),
    -- A 类唯一约束（ADR-004）：doc_no 是业务可重建的编码，用**普通索引**不用唯一索引
    -- （逻辑删除下唯一索引会把「删掉再用同名」变成不可用；唯一性由 Service 层校验活跃行保证）
    KEY idx_ai_doc_no (doc_no),
    KEY idx_ai_doc_parse_status (parse_status, create_time),
    KEY idx_ai_doc_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'AI 知识库文档';

-- ---------------------------------------------------------------------------
-- bc_ai_chat_session：会话
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bc_ai_chat_session (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '编号',
    session_no      VARCHAR(64)  NOT NULL COMMENT '会话编号（对外）',
    title           VARCHAR(255) NOT NULL DEFAULT '新对话' COMMENT '会话标题（取首条问题前 N 字）',
    user_id         BIGINT       NOT NULL COMMENT '所属用户（会话按用户隔离）',
    -- 会话级检索范围：空表示全库检索；否则限定这些分类
    -- 例：用户只想问「材料制度」，就限定 category='policy'
    scope_category  VARCHAR(128) NOT NULL DEFAULT '' COMMENT '检索范围分类（逗号分隔，空=全库）',
    -- 消息计数与 token 累计（用于展示与成本核算，避免每次都 COUNT）
    message_count   INTEGER      NOT NULL DEFAULT 0 COMMENT '消息条数',
    total_tokens    INTEGER      NOT NULL DEFAULT 0 COMMENT '累计消耗 token',
    -- BaseDO 六字段
    tenant_id       BIGINT       NOT NULL DEFAULT 0 COMMENT '租户编号',
    creator         VARCHAR(64)  DEFAULT '' COMMENT '创建者',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updater         VARCHAR(64)  DEFAULT '' COMMENT '更新者',
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted         BIT(1)       NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (id),
    KEY idx_ai_session_no (session_no),
    KEY idx_ai_session_user (user_id, create_time),
    KEY idx_ai_session_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'AI 对话会话';

-- ---------------------------------------------------------------------------
-- bc_ai_chat_message：消息（含引用溯源）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bc_ai_chat_message (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '编号',
    session_id      BIGINT       NOT NULL COMMENT '所属会话',
    -- 角色：user / assistant
    role            VARCHAR(16)  NOT NULL COMMENT '角色：user/assistant',
    content         LONGTEXT     NOT NULL COMMENT '消息正文（assistant 为模型输出全文）',
    -- 引用溯源：回答所依据的 chunk id 列表（JSON 数组）
    -- 为什么存 id 列表而不是把 chunk 内容复制一份：
    --   ① 避免同一段原文在多条消息里重复存储；
    --   ② chunk 若因重新解析而变化，展示时能追到最新版本；
    --   ③ 前端按 id 批量查详情，天然支持「点击引用跳转到原文」。
    ref_chunk_ids   JSON         DEFAULT NULL COMMENT '引用的 chunk id 列表（JSON 数组）',
    -- 检索相关度与拒答：拒答时 rej_reason 非空，便于统计「拒答率」与调阈值
    top_score       DECIMAL(6,4) DEFAULT NULL COMMENT '最高检索相关度（0~1）',
    rejected        BIT(1)       NOT NULL DEFAULT b'0' COMMENT '是否拒答（相关度低于阈值）',
    reject_reason   VARCHAR(255) DEFAULT NULL COMMENT '拒答原因',
    -- 本次调用用量（成本核算的最小粒度）
    prompt_tokens   INTEGER      NOT NULL DEFAULT 0 COMMENT '提示词 token 数',
    completion_tokens INTEGER    NOT NULL DEFAULT 0 COMMENT '生成 token 数',
    latency_ms      INTEGER      NOT NULL DEFAULT 0 COMMENT '端到端耗时',
    -- 本次用的模型（换模型后能对比质量）
    llm_model       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '本次使用的 chat 模型',
    -- BaseDO 六字段
    tenant_id       BIGINT       NOT NULL DEFAULT 0 COMMENT '租户编号',
    creator         VARCHAR(64)  DEFAULT '' COMMENT '创建者',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updater         VARCHAR(64)  DEFAULT '' COMMENT '更新者',
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted         BIT(1)       NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (id),
    KEY idx_ai_msg_session (session_id, id),
    KEY idx_ai_msg_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'AI 对话消息';

-- ---------------------------------------------------------------------------
-- 菜单（一期只加一个「知识库」目录 + 两个页面）
-- ---------------------------------------------------------------------------
INSERT INTO system_menu (name, permission, type, sort, parent_id, path, icon, component, component_name,
                         status, visible, keep_alive, always_show, creator, create_time, updater, update_time, deleted)
SELECT 'AI 知识库', '', 1, 60, 0, '/ai', 'ep:magic-stick', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'
WHERE NOT EXISTS (SELECT 1 FROM system_menu WHERE path = '/ai' AND deleted = b'0');
