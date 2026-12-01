-- =============================================================================
-- 筑云 BuildCloud — RAG 优化实验记录表扩展（W8，plan-sp-rag-optimization Phase 1）
--
-- 在 W7-P1 创建的 bc_ai_experiment 基础上，补充**检索层指标**字段。
--
-- 为什么需要这些字段（plan-sp-rag-optimization §5.3）：
--   W7 只有「答对率」一个指标，一轮评测要烧 32k token。
--   补上 Recall@K / Hit@K / MRR / ContextPrecision / ContextRecall 后，
--   分块、索引、召回、融合、向量库五大层的实验**全部零 LLM 成本**，可以放心多跑几组。
--
-- 幂等：全部用 ADD COLUMN IF NOT EXISTS，可重复执行。
-- =============================================================================

-- 检索层指标（零成本，不需要调 LLM）
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS recall_at_k      NUMERIC(5,4);
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS hit_at_k         NUMERIC(5,4);
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS mrr              NUMERIC(5,4);
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS context_precision NUMERIC(5,4);
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS context_recall   NUMERIC(5,4);

-- 评测规模与分层（便于按难度层分析）
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS total_cases      INTEGER;
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS level_breakdown  JSONB;

-- 延迟分位（性能代价）
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS p50_latency_ms   INTEGER;
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS p95_latency_ms   INTEGER;

-- 向量库标识（为 pgvector vs Qdrant 对比准备）
ALTER TABLE bc_ai_experiment ADD COLUMN IF NOT EXISTS vector_store     VARCHAR(32) DEFAULT 'pgvector';

COMMENT ON COLUMN bc_ai_experiment.recall_at_k IS '检索召回率：正确 chunk 是否被捞到';
COMMENT ON COLUMN bc_ai_experiment.hit_at_k IS '命中率：正确 chunk 是否在最终 topK 内';
COMMENT ON COLUMN bc_ai_experiment.mrr IS '平均倒数排名：排序质量';
COMMENT ON COLUMN bc_ai_experiment.context_precision IS '送入 LLM 的块中有多少相关（Prompt 质量）';
COMMENT ON COLUMN bc_ai_experiment.context_recall IS '答案所需信息有多少被送入（Prompt 质量）';
COMMENT ON COLUMN bc_ai_experiment.vector_store IS '向量库实现：pgvector / qdrant';
