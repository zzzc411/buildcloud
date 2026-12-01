package com.buildcloud.ai.framework.datasource;

import cn.iocoder.yudao.framework.test.core.ut.BaseDbUnitTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PG 向量库连通性与向量检索验证（W7-P1 验收项：双源连通 + 向量能力）
 *
 * <p><b>本测试不需要 API Key</b>：只验证「能连上 PG、能插入 vector、能吃 HNSW 索引做余弦检索」。
 * 真正的向量化链路（调百炼 API）在 Phase 2 才涉及。</p>
 *
 * <h3>为什么继承 BaseDbUnitTest 而不是裸 @SpringBootTest</h3>
 * <p>裸 {@code @SpringBootTest} 会加载完整的 {@code AiServerApplication}，进而走 Nacos 配置拉取、
 * 全量 starter 装配——结果是测试环境的 {@code application-unit-test.yaml} 被远端配置覆盖，
 * 且启动慢、依赖多。{@code BaseDbUnitTest} 用了一个极简的 {@code Application} 内部类
 * （只装配 MyBatis + 数据源），这也是本仓库其它模块单测的统一做法。</p>
 *
 * <h3>为什么要连真 PG 而不是 H2</h3>
 * <p>H2 没有 {@code vector} 类型、没有 {@code <=>} 余弦算子、没有 HNSW 索引。
 * 用 H2 测向量检索等于测了个假的东西（lessons L3-19/L3-23 同类教训）。
 * 所以本测试**显式依赖 bc-postgres 容器**，未起容器时会失败而非静默跳过——这是故意的。</p>
 *
 * @author buildcloud
 */
@Import({AiVectorDataSourceFactory.class})
public class PostgresVectorConnectivityTest extends BaseDbUnitTest {

    @Autowired
    private AiVectorDataSourceFactory vectorDataSourceFactory;

    private JdbcTemplate pgJdbcTemplate;

    @BeforeEach
    public void setUpPg() {
        this.pgJdbcTemplate = vectorDataSourceFactory.jdbcTemplate();
    }

    /**
     * ① 连通性：能执行最简单的 SELECT
     */
    @Test
    public void testConnect_selectOne() {
        Integer one = pgJdbcTemplate.queryForObject("SELECT 1", Integer.class);
        assertEquals(1, one, "PG 连通性失败");
    }

    /**
     * ② pgvector 扩展已安装
     */
    @Test
    public void testExtension_vectorInstalled() {
        List<Map<String, Object>> rows = pgJdbcTemplate.queryForList(
                "SELECT extname, extversion FROM pg_extension WHERE extname = 'vector'");
        assertFalse(rows.isEmpty(), "pgvector 扩展未安装，请执行 sql/buildcloud/16-ai-pgvector.sql");
        assertEquals("vector", rows.get(0).get("extname"));
    }

    /**
     * ③ 表结构：bc_ai_chunk 的 embedding 列存在且类型为 vector
     */
    @Test
    public void testSchema_chunkTableEmbeddingColumn() {
        Map<String, Object> col = pgJdbcTemplate.queryForMap(
                "SELECT data_type, udt_name FROM information_schema.columns "
                        + "WHERE table_name = 'bc_ai_chunk' AND column_name = 'embedding'");
        assertEquals("USER-DEFINED", col.get("data_type"));
        assertEquals("vector", col.get("udt_name"));
    }

    /**
     * ④ HNSW 索引存在（检索性能的前提）
     */
    @Test
    public void testIndex_hnswExists() {
        List<Map<String, Object>> idx = pgJdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes "
                        + "WHERE tablename = 'bc_ai_chunk' AND indexname = 'idx_ai_chunk_embedding_hnsw'");
        assertFalse(idx.isEmpty(), "HNSW 向量索引不存在");
    }

    /**
     * ⑤ <b>核心验收</b>：真实写入 + 余弦相似度检索
     *
     * <p>造 3 个 chunk，向量手工构造为可区分的形状，然后按余弦距离查：
     * 方向相同的应排第一，方向相反的应排最后。</p>
     */
    @Test
    public void testVector_insertAndCosineSearch() {
        long docId = 9_999_001L;
        pgJdbcTemplate.update("DELETE FROM bc_ai_chunk WHERE doc_id = ?", docId);
        try {
            // A = 全 0.1（基准方向）
            // B = 全 0.1，但第 0 维取反（与 A 方向接近但略有差异）
            // C = 全 -0.1（与 A 方向完全相反）
            insertChunk(docId, 0, "向量A：材料验收规范", vectorLiteral(0.1, false));
            insertChunk(docId, 1, "向量B：材料验收规范（变体）", vectorLiteral(0.1, true));
            insertChunk(docId, 2, "向量C：完全不相关的内容", vectorLiteral(-0.1, false));

            String queryVec = vectorLiteral(0.1, false);
            List<Map<String, Object>> hits = pgJdbcTemplate.queryForList(
                    "SELECT chunk_index, content, 1 - (embedding <=> ?::vector) AS similarity "
                            + "FROM bc_ai_chunk WHERE doc_id = ? ORDER BY embedding <=> ?::vector LIMIT 3",
                    queryVec, docId, queryVec);

            assertEquals(3, hits.size(), "应召回 3 条");
            int topIndex = ((Number) hits.get(0).get("chunk_index")).intValue();
            assertNotEquals(2, topIndex, "余弦检索错误：方向相反的向量不应排第一");

            double topSim = ((Number) hits.get(0).get("similarity")).doubleValue();
            double lastSim = ((Number) hits.get(2).get("similarity")).doubleValue();
            assertTrue(topSim > lastSim, "排序错误：相似度应降序");
            // C 与 A 方向相反 → 余弦相似度应接近 -1
            assertTrue(lastSim < 0.5, "方向相反的向量相似度应显著低，实际 " + lastSim);
        } finally {
            pgJdbcTemplate.update("DELETE FROM bc_ai_chunk WHERE doc_id = ?", docId);
        }
    }

    /**
     * ⑥ 向量维度校验：插错维度应被 PG 拒绝（证明表结构约束真实生效）
     *
     * <p>这条是「维度决策」的保护：如果将来有人把 embedding 模型换成 1536 维却没改表，
     * 这里会立刻失败，而不是等到检索时才出现诡异的精度问题。</p>
     */
    @Test
    public void testVector_wrongDimensionRejected() {
        long docId = 9_999_002L;
        try {
            // 构造一个 3 维向量（远小于 1024）→ PG 应拒绝
            assertThrows(Exception.class, () -> pgJdbcTemplate.update(
                    "INSERT INTO bc_ai_chunk (id, doc_id, chunk_index, content, embedding, tenant_id) "
                            + "VALUES (?, ?, 0, ?, ?::vector, 1)",
                    docId * 100, docId, "维度过短", "[0.1,0.2,0.3]"),
                    "维度不匹配的向量应被 PG 拒绝，若未拒绝说明表结构没定好维度");
        } finally {
            pgJdbcTemplate.update("DELETE FROM bc_ai_chunk WHERE doc_id = ?", docId);
        }
    }

    // ============================================================ 辅助

    private void insertChunk(long docId, int index, String content, String vectorLiteral) {
        pgJdbcTemplate.update(
                "INSERT INTO bc_ai_chunk (id, doc_id, chunk_index, content, embedding, char_count, tenant_id) "
                        + "VALUES (?, ?, ?, ?, ?::vector, ?, 1)",
                docId * 100 + index, docId, index, content, vectorLiteral, content.length());
    }

    /** 构造 PG vector 字面量：'[0.1,0.1,...]'（1024 维） */
    private String vectorLiteral(double base, boolean flipFirst) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1024; i++) {
            if (i > 0) {
                sb.append(',');
            }
            float v = (i == 0 && flipFirst) ? (float) -base : (float) base;
            sb.append(v);
        }
        return sb.append(']').toString();
    }
}
