package com.buildcloud.ai.service.eval;

import com.buildcloud.ai.framework.datasource.AiVectorDataSourceFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实验记录器（W8，plan-sp-rag-optimization Phase 1）
 *
 * <h3>为什么要把实验写进数据库而不是只写日志</h3>
 * <ol>
 *   <li><b>可对比</b>：跑 7 组实验后，能一条 SQL 拉出「每层的指标变化」，直接做成面试用的趋势表；</li>
 *   <li><b>可复查</b>：几个月后回看「当时为什么选 chunk=200」，有完整配置快照；</li>
 *   <li><b>防自欺</b>：数据落地后无法"记错"，比翻日志可靠。</li>
 * </ol>
 *
 * <h3>记录内容</h3>
 * <p>每跑一组实验写一行 {@code bc_ai_experiment}，包含：</p>
 * <ul>
 *   <li>{@code batch_no}：批次（如 {@code W8-E1-chunk-size}）</li>
 *   <li>{@code factor} + {@code factor_value}：这组实验改了什么</li>
 *   <li>{@code baseline_config}：其余条件的完整快照（保证可复现）</li>
 *   <li>5 个检索指标 + 答对率 + 延迟</li>
 * </ul>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class ExperimentRecorder {

    private final AiVectorDataSourceFactory dataSourceFactory;
    private final ObjectMapper objectMapper;

    public ExperimentRecorder(AiVectorDataSourceFactory dataSourceFactory, ObjectMapper objectMapper) {
        this.dataSourceFactory = dataSourceFactory;
        this.objectMapper = objectMapper;
    }

    /**
     * 记录一组实验
     *
     * @param batchNo        批次号
     * @param factor         实验因子（chunk_size / ef_search / fusion_mode / rerank / vector_store ...）
     * @param factorValue    因子取值（任意对象，会转 JSON）
     * @param baselineConfig 其余配置快照
     * @param metrics        检索指标
     * @param accuracy       答对率（可为 null，纯检索实验不测）
     * @param avgLatencyMs   平均延迟
     */
    public void record(String batchNo, String factor, Object factorValue,
                       Map<String, Object> baselineConfig,
                       RetrievalMetrics.Aggregate metrics,
                       Double accuracy, Long avgLatencyMs, String note) {
        String sql = "INSERT INTO bc_ai_experiment "
                + "(batch_no, factor, factor_value, baseline_config, hit_rate, avg_latency_ms, "
                + " recall_at_k, hit_at_k, mrr, context_precision, context_recall, "
                + " total_cases, level_breakdown, note, vector_store) "
                + "VALUES (?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)";
        try {
            dataSourceFactory.jdbcTemplate().update(sql,
                    batchNo,
                    factor,
                    toJson(factorValue),
                    toJson(baselineConfig),
                    accuracy,
                    avgLatencyMs,
                    metrics == null ? null : metrics.getRecall(),
                    metrics == null ? null : metrics.getHit(),
                    metrics == null ? null : metrics.getMrr(),
                    metrics == null ? null : metrics.getPrecision(),
                    metrics == null ? null : metrics.getContextRecall(),
                    metrics == null ? null : metrics.getTotalCases(),
                    null,  // level_breakdown 由调用方按需填
                    note,
                    "pgvector");
            log.info("[record][实验已记录] batch={} factor={}={} {}",
                    batchNo, factor, toJson(factorValue),
                    metrics == null ? "" : metrics.summary());
        } catch (Exception e) {
            // 记录失败不应中断实验（实验本身的数据比记录更重要）
            log.error("[record][实验记录失败（不中断实验）] batch={} factor={}", batchNo, factor, e);
        }
    }

    /**
     * 便捷方法：构造基线配置快照
     */
    public static Map<String, Object> configSnapshot(String embeddingModel, int dimension,
                                                     int chunkSize, int overlap,
                                                     int vectorTopK, int keywordTopK, int finalTopK,
                                                     double vectorWeight, double keywordWeight,
                                                     double rejectThreshold, String chatModel) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("embedding_model", embeddingModel);
        m.put("embedding_dim", dimension);
        m.put("chunk_size", chunkSize);
        m.put("chunk_overlap", overlap);
        m.put("vector_top_k", vectorTopK);
        m.put("keyword_top_k", keywordTopK);
        m.put("final_top_k", finalTopK);
        m.put("vector_weight", vectorWeight);
        m.put("keyword_weight", keywordWeight);
        m.put("reject_threshold", rejectThreshold);
        m.put("chat_model", chatModel);
        return m;
    }

    /**
     * 查询某批次的所有实验（用于生成对比报告）
     */
    public java.util.List<Map<String, Object>> queryBatch(String batchNo) {
        return dataSourceFactory.jdbcTemplate().queryForList(
                "SELECT factor, factor_value, recall_at_k, hit_at_k, mrr, context_precision, "
                        + "context_recall, hit_rate, avg_latency_ms, total_cases, note "
                        + "FROM bc_ai_experiment WHERE batch_no = ? ORDER BY id",
                batchNo);
    }

    private String toJson(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof String s) {
            return "\"" + s.replace("\"", "\\\"") + "\"";
        }
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "\"" + o.toString().replace("\"", "\\\"") + "\"";
        }
    }
}
