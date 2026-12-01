package com.buildcloud.ai.dal.vector;

import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

/**
 * 向量库仓储（PG + pgvector）
 *
 * <h3>为什么只有这几条 SQL，不用 MyBatis</h3>
 * <p>向量类型（{@code ::vector}）、余弦距离算子（{@code <=>}）、pg_trgm 相似度（{@code %}）
 * 都是 PG 方言。MyBatis 需要额外写 TypeHandler 才能映射 {@code float[]}，
 * 而本项目对向量库的操作用一只手数得过来，直接 JdbcTemplate 更清晰、更好排查。</p>
 *
 * <h3>关键：所有查询必须带 tenant_id</h3>
 * <p>PG 侧不走基座多租户插件（插件只拦 MySQL 的 MyBatis SQL），所以**租户隔离必须手写**。
 * 漏掉这个条件 = 跨租户数据泄漏，是 R 级缺陷。每个方法都强制传 tenantId。</p>
 *
 * <h3>为什么写入用批量 insert 而不是 COPY</h3>
 * <p>一个文档几百个 chunk，批量 insert（每批 100）已经够快；COPY 需要临时文件/流式协议，
 * 复杂度不划算。若将来单个文档上万个 chunk，再考虑 COPY。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Repository
public class VectorChunkRepository {

    private static final int BATCH_SIZE = 100;

    private final AiVectorDataSourceFactory dataSourceFactory;

    public VectorChunkRepository(AiVectorDataSourceFactory dataSourceFactory) {
        this.dataSourceFactory = dataSourceFactory;
    }

    /**
     * 批量写入 chunk（同一事务内，先删旧再插新）
     *
     * @param docId     文档编号
     * @param chunks    待写入的分块（含向量）
     * @param tenantId  租户编号
     */
    public void replaceChunks(Long docId, List<ChunkRow> chunks, Long tenantId) {
        var jdbc = dataSourceFactory.jdbcTemplate();
        // 先删该文档的旧块：支持「重新解析」场景，避免新旧向量混杂
        int deleted = jdbc.update("DELETE FROM bc_ai_chunk WHERE doc_id = ? AND tenant_id = ?",
                docId, tenantId);
        if (deleted > 0) {
            log.info("[replaceChunks][删除旧分块 docId={} count={}]", docId, deleted);
        }
        if (chunks == null || chunks.isEmpty()) {
            return;
        }

        String sql = "INSERT INTO bc_ai_chunk "
                + "(id, doc_id, chunk_index, content, embedding, char_count, token_estimate, metadata, tenant_id) "
                + "VALUES (?, ?, ?, ?, ?::vector, ?, ?, ?::jsonb, ?)";

        for (int start = 0; start < chunks.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, chunks.size());
            List<Object[]> batchArgs = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                ChunkRow row = chunks.get(i);
                batchArgs.add(new Object[]{
                        row.getId(), row.getDocId(), row.getChunkIndex(), row.getContent(),
                        toVectorLiteral(row.getEmbedding()),
                        row.getCharCount(), row.getTokenEstimate(),
                        row.getMetadata() == null ? "{}" : row.getMetadata(),
                        row.getTenantId()
                });
            }
            jdbc.batchUpdate(sql, batchArgs);
        }
        log.info("[replaceChunks][写入完成 docId={} count={} tenantId={}]",
                docId, chunks.size(), tenantId);
    }

    /**
     * 向量相似度检索（余弦距离，HNSW 索引）
     *
     * @param queryVector 查询向量
     * @param topK        返回条数
     * @param tenantId    租户编号
     * @param docIds      限定文档范围（null 或空 = 全库）
     * @return 命中列表（按相似度降序）
     */
    public List<SearchHit> searchByVector(float[] queryVector, int topK, Long tenantId, List<Long> docIds) {
        var jdbc = dataSourceFactory.jdbcTemplate();
        String vectorLiteral = toVectorLiteral(queryVector);

        StringBuilder sql = new StringBuilder(
                "SELECT id, doc_id, chunk_index, content, "
                        // 余弦相似度 = 1 - 余弦距离；距离算子 <=> 会走 HNSW 索引
                        + "1 - (embedding <=> ?::vector) AS similarity "
                        + "FROM bc_ai_chunk WHERE tenant_id = ? AND embedding IS NOT NULL ");
        if (docIds != null && !docIds.isEmpty()) {
            sql.append("AND doc_id = ANY(?) ");
        }
        sql.append("ORDER BY embedding <=> ?::vector LIMIT ?");

        List<Object> args = new ArrayList<>();
        args.add(vectorLiteral);
        args.add(tenantId);
        if (docIds != null && !docIds.isEmpty()) {
            args.add(jdbc.getDataSource() == null ? null : buildLongArray(docIds));
        }
        args.add(vectorLiteral);
        args.add(topK);

        List<SearchHit> hits = jdbc.query(sql.toString(), (rs, rowNum) -> {
            SearchHit hit = new SearchHit();
            hit.setChunkId(rs.getLong("id"));
            hit.setDocId(rs.getLong("doc_id"));
            hit.setChunkIndex(rs.getInt("chunk_index"));
            hit.setContent(rs.getString("content"));
            hit.setSimilarity(rs.getDouble("similarity"));
            return hit;
        }, args.toArray());
        log.debug("[searchByVector][命中 {} 条 topK={} tenantId={}]", hits.size(), topK, tenantId);
        return hits;
    }

    /**
     * 关键词检索（pg_trgm 三元组相似度）
     *
     * <p>为什么用 {@code similarity()} 显式阈值而不是 {@code %} 操作符（W7-P2 实证）：</p>
     * <ul>
     *   <li>{@code LIKE '%关键词%'} 无法用索引（前缀通配），chunk 多了就是全表扫；</li>
     *   <li>{@code %} 操作符确实走 GIN(trgm) 索引，但它用的是 <b>{@code pg_trgm.similarity_threshold}
     *       全局阈值（默认 0.3）</b>——对「短关键词 vs 长段落」这种场景**几乎永远不命中**。
     *       实测：搜 "GB50300" 时，该串与一个 80 字段落的三元组相似度只有约 0.05，
     *       远低于 0.3，于是明明文档里有这个编号却召回不到；</li>
     *   <li>混合检索里关键词通道的职责恰恰是<b>专有名词/编号的精确命中</b>（向量检索最容易漏的），
     *       用全局阈值等于把这个通道废掉。</li>
     * </ul>
     *
     * <p><b>解法</b>：用 {@code similarity(content, ?) >= ?} 显式传阈值（默认 0.01），
     * 这样既能走 GIN 索引（PG 优化器对 {@code similarity()} 也有索引加速），
     * 又能把阈值调到适合「短词找长文」的量级。阈值可通过
     * {@code buildcloud.ai.retrieval.keyword-similarity-threshold} 配置，供 Phase 5 调参。</p>
     *
     * @param query     查询文本
     * @param topK      返回条数
     * @param tenantId  租户编号
     * @param docIds    限定文档范围
     * @param threshold trgm 相似度下限（0.01 表示「有任意 1 个三元组重叠」即可）
     * @return 命中列表（按 trgm 相似度降序）
     */
    public List<SearchHit> searchByKeyword(String query, int topK, Long tenantId,
                                           List<Long> docIds, double threshold) {
        var jdbc = dataSourceFactory.jdbcTemplate();
        if (query == null || query.isBlank()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder(
                "SELECT id, doc_id, chunk_index, content, similarity(content, ?) AS similarity "
                        + "FROM bc_ai_chunk WHERE tenant_id = ? ");
        List<Object> args = new ArrayList<>();
        args.add(query);
        args.add(tenantId);
        if (docIds != null && !docIds.isEmpty()) {
            sql.append("AND doc_id = ANY(?) ");
            args.add(buildLongArray(docIds));
        }
        sql.append("AND similarity(content, ?) >= ? ORDER BY similarity(content, ?) DESC LIMIT ?");
        args.add(query);
        args.add(threshold);
        args.add(query);
        args.add(topK);

        List<SearchHit> hits = jdbc.query(sql.toString(), (rs, rowNum) -> {
            SearchHit hit = new SearchHit();
            hit.setChunkId(rs.getLong("id"));
            hit.setDocId(rs.getLong("doc_id"));
            hit.setChunkIndex(rs.getInt("chunk_index"));
            hit.setContent(rs.getString("content"));
            hit.setSimilarity(rs.getDouble("similarity"));
            return hit;
        }, args.toArray());
        log.debug("[searchByKeyword][命中 {} 条 topK={} threshold={}]", hits.size(), topK, threshold);
        return hits;
    }

    /**
     * 关键词检索（默认阈值 0.01 的重载，便于单测直接调用）
     */
    public List<SearchHit> searchByKeyword(String query, int topK, Long tenantId, List<Long> docIds) {
        return searchByKeyword(query, topK, tenantId, docIds, DEFAULT_KEYWORD_THRESHOLD);
    }

    /**
     * trgm 相似度默认下限
     *
     * <p>为什么是 0.01 而不是 PG 默认的 0.3：见 {@link #searchByKeyword} 的说明——
     * 短关键词与长段落的 trgm 相似度天然很低（实测 "GB50300" 对 80 字段落约 0.05），
     * 0.3 会让关键词通道完全失效。0.01 表示「至少有一个三元组重叠」，足够召回且噪声可控。</p>
     */
    public static final double DEFAULT_KEYWORD_THRESHOLD = 0.01;

    /**
     * 取某文档的相邻块（用于「命中块前后各带一块」的上下文扩展）
     *
     * @param docId       文档编号
     * @param chunkIndex  基准块序号
     * @param range       前后各取几块
     * @param tenantId    租户编号
     * @return 相邻块（按 chunk_index 升序）
     */
    public List<SearchHit> findNeighborChunks(Long docId, int chunkIndex, int range, Long tenantId) {
        var jdbc = dataSourceFactory.jdbcTemplate();
        String sql = "SELECT id, doc_id, chunk_index, content, 0 AS similarity FROM bc_ai_chunk "
                + "WHERE doc_id = ? AND tenant_id = ? AND chunk_index BETWEEN ? AND ? "
                + "ORDER BY chunk_index";
        return jdbc.query(sql, (rs, rowNum) -> {
            SearchHit hit = new SearchHit();
            hit.setChunkId(rs.getLong("id"));
            hit.setDocId(rs.getLong("doc_id"));
            hit.setChunkIndex(rs.getInt("chunk_index"));
            hit.setContent(rs.getString("content"));
            hit.setSimilarity(0d);
            return hit;
        }, docId, tenantId, chunkIndex - range, chunkIndex + range);
    }

    /**
     * 统计某文档的 chunk 数（验收断言「chunk 数 == 文档状态里的分块数」用）
     */
    public int countByDocId(Long docId, Long tenantId) {
        Integer count = dataSourceFactory.jdbcTemplate().queryForObject(
                "SELECT COUNT(*) FROM bc_ai_chunk WHERE doc_id = ? AND tenant_id = ?",
                Integer.class, docId, tenantId);
        return count == null ? 0 : count;
    }

    /**
     * 删除文档的全部 chunk（删文档时调用）
     */
    public int deleteByDocId(Long docId, Long tenantId) {
        return dataSourceFactory.jdbcTemplate().update(
                "DELETE FROM bc_ai_chunk WHERE doc_id = ? AND tenant_id = ?", docId, tenantId);
    }

    // ============================================================ 辅助

    /** float[] → PG vector 字面量 '[0.1,0.2,...]' */
    static String toVectorLiteral(float[] vector) {
        if (vector == null || vector.length == 0) {
            throw new IllegalArgumentException("向量不能为空");
        }
        StringBuilder sb = new StringBuilder(vector.length * 8).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    /** List<Long> → JDBC 数组（PG 的 ANY(?) 需要 Array 类型） */
    private java.sql.Array buildLongArray(List<Long> ids) {
        try {
            var conn = dataSourceFactory.dataSource().getConnection();
            try {
                return conn.createArrayOf("bigint", ids.toArray(new Long[0]));
            } finally {
                conn.close();
            }
        } catch (Exception e) {
            throw new IllegalStateException("构造 bigint[] 数组失败: " + e.getMessage(), e);
        }
    }

    /**
     * 检索命中项
     */
    @lombok.Data
    public static class SearchHit {
        private Long chunkId;
        private Long docId;
        private Integer chunkIndex;
        private String content;
        /** 相似度（向量：余弦 0~1；关键词：trgm 0~1；相邻块扩展时为 0） */
        private Double similarity;
    }

    /**
     * 待写入的分块行
     */
    @lombok.Data
    @lombok.Builder
    public static class ChunkRow {
        private Long id;
        private Long docId;
        private Integer chunkIndex;
        private String content;
        private float[] embedding;
        private Integer charCount;
        private Integer tokenEstimate;
        private String metadata;
        private Long tenantId;
    }
}
