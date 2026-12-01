-- =============================================================================
-- 筑云 BuildCloud — AI/RAG 向量库建表（PostgreSQL 17 + pgvector 0.8.7）
--
-- 对应 spec §5.5「向量与分块存 PostgreSQL + pgvector」。
-- 执行方式：在 bc-postgres 容器内以 buildcloud_ai 库执行，脚本可重复执行。
--
-- 设计说明（为什么只有 1 张向量表）：
-- 文档/会话/消息三类是**业务结构化数据**，放 MySQL（跟其他域一致，走 BaseDO/租户隔离）；
-- 只有 embedding 需要 PG 的向量类型与索引，因此 PG 只存 chunk（含向量）。
-- 跨库关联用 doc_id / chunk_id（业务主键），不用外键——跨库外键在分片/迁移时是负债。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 扩展：向量类型（幂等）
-- ---------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS vector;

-- ---------------------------------------------------------------------------
-- bc_ai_chunk：文档分块 + 向量
--
-- 聚合粒度说明：一个文档切 N 个 chunk，每个 chunk 存一段原文 + 一条向量。
-- 检索时按向量相似度捞 topK 个 chunk，把它们的 content 拼成上下文喂给 LLM。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bc_ai_chunk (
    -- 主键：业务侧生成的雪花 ID（与 MySQL 侧 doc_id 同源策略，见 ADR-008）
    id              BIGINT       PRIMARY KEY,

    -- 所属文档（关联 MySQL 的 bc_ai_doc.id），检索结果回查文档名用
    doc_id          BIGINT       NOT NULL,

    -- 分块序号（0 起），用于「相邻块扩展」与调试时还原原文顺序
    chunk_index     INTEGER      NOT NULL,

    -- 分块正文（未清洗前的原文片段，保留给 LLM 做上下文）
    content         TEXT         NOT NULL,

    -- 向量：维度 1024，对应 qwen3.7-text-embedding-flash 默认维度
    -- 为什么是 1024 而不是 2048：flash 版最高只支持 1024；且 1024 维在
    -- 「中文制度文档检索」场景下与 2048 的召回差异极小（见选型实验记录），
    -- 存储与检索成本减半。维度定稿后**改起来要重建全量向量**，故记 ADR-008。
    embedding       vector(1024),

    -- chunk 的字符数 / 估算 token 数：用于上下文预算控制与调参对比
    char_count      INTEGER,
    token_estimate  INTEGER,

    -- 元数据（文档名、章节标题、页码等），检索时可过滤/展示
    metadata        JSONB        DEFAULT '{}'::jsonb,

    -- 审计字段（与 MySQL 侧口径一致；PG 侧不做逻辑删除，物理删更简单）
    tenant_id       BIGINT       NOT NULL DEFAULT 1,
    create_time     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- ---------------------------------------------------------------------------
-- 索引
-- ---------------------------------------------------------------------------

-- ① HNSW 向量索引（余弦距离）
-- 为什么选 HNSW 而不是 IVFFlat：
--   · IVFFlat 需要预先知道数据量来设 lists，且**建索引时必须已有数据**（否则聚类中心为空）；
--   · HNSW 支持增量插入、召回率高、无需调参，适合「文档陆续上传」的知识库场景；
--   · 代价是内存占用更高、构建更慢——本项目文档量级（几十份、几千 chunk）完全可接受。
-- 距离算子：vector_cosine_ops（归一化向量的余弦相似度，是文本 embedding 的标准口径）。
CREATE INDEX IF NOT EXISTS idx_ai_chunk_embedding_hnsw
    ON bc_ai_chunk USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- ② 按文档查（重解析时先删旧 chunk / 统计分块数）
CREATE INDEX IF NOT EXISTS idx_ai_chunk_doc
    ON bc_ai_chunk (doc_id, chunk_index);

-- ③ 租户隔离（多租户查询必带）
CREATE INDEX IF NOT EXISTS idx_ai_chunk_tenant
    ON bc_ai_chunk (tenant_id);

-- ④ 关键词检索：pg_trgm 三元组索引
-- 为什么用 pg_trgm 而不是 to_tsvector 全文检索：
--   · PG 默认的 simple 分词器**不切中文**（整句当一个 token），中文全文检索必须装
--     zhparser/pg_jieba 插件，而当前 pgvector 官方镜像**不含**这两个插件（实测确认）；
--   · pg_trgm 按字符三元组匹配，对中文天然有效（无需分词），且支持相似度排序；
--   · 取舍：trgm 对长文本的语义召回不如真正的 BM25，但作为「专有名词/编号精确匹配」
--     的补充手段足够（例：「GB50300」「C30」这类关键词，向量检索反而容易漏）。
--   · 这也正是「混合检索」在本项目成立的原因：向量管语义，trgm 管字面。
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX IF NOT EXISTS idx_ai_chunk_content_trgm
    ON bc_ai_chunk USING gin (content gin_trgm_ops);

-- ---------------------------------------------------------------------------
-- 选型实验记录表：把「换模型/换参数」的效果差异落库，便于横向对比
--
-- 为什么放 PG 而不是 MySQL：它是 AI 域的实验产物，与 chunk 强相关，
-- 且查询时经常要 JOIN chunk 的统计信息。放同库省一次跨库查询。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS bc_ai_experiment (
    id              BIGSERIAL    PRIMARY KEY,
    -- 实验批次（同一批次内多个维度对比）
    batch_no        VARCHAR(64)  NOT NULL,
    -- 实验项：embedding_model / dimension / chunk_size / chunk_overlap / top_k /
    --         hybrid_weight / rerank_enabled
    factor          VARCHAR(64)  NOT NULL,
    -- 该因子的取值（JSON，因为不同因子取值类型不同：数字/字符串/布尔）
    factor_value    JSONB        NOT NULL,
    -- 其余固定条件（基线配置快照），保证实验可复现
    baseline_config JSONB        NOT NULL,
    -- 结果指标
    hit_rate        NUMERIC(5,4),          -- 答对率（引用正确即算对）
    avg_latency_ms  INTEGER,
    avg_cost_cny    NUMERIC(10,6),
    -- 备注（观察到的现象/结论）
    note            TEXT,
    create_time     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ai_experiment_batch
    ON bc_ai_experiment (batch_no, factor);

COMMENT ON TABLE bc_ai_chunk IS 'AI 知识库文档分块与向量（pgvector）';
COMMENT ON COLUMN bc_ai_chunk.embedding IS 'qwen3.7-text-embedding-flash 输出的 1024 维向量，余弦距离';
COMMENT ON TABLE bc_ai_experiment IS 'RAG 选型实验记录（换模型/调参的效果对比）';
