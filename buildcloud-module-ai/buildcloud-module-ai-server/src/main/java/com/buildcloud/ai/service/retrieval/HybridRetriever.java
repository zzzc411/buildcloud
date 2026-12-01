package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索（向量 + 关键词）与结果融合
 *
 * <h3>为什么必须混合检索</h3>
 * <p>两条通道各有盲区，且盲区**互补**：</p>
 * <table>
 *   <tr><th>通道</th><th>擅长</th><th>盲区</th></tr>
 *   <tr><td>向量</td><td>语义相近（「混凝土」≈「砼」）</td>
 *       <td><b>专有名词/编号</b>（GB50300、C30、合同编号）——这些词在 embedding 空间里区分度低</td></tr>
 *   <tr><td>关键词</td><td>精确字面命中（编号、型号、标准号）</td>
 *       <td>同义词、换个说法就找不到</td></tr>
 * </table>
 * <p>工程文档里两类查询都大量存在（「验收标准怎么规定」是语义，「GB50300 第 5.2 条」是字面），
 * 所以混合是必需而非锦上添花。spec §6.6 也明确要求「混合检索与 rerank」。</p>
 *
 * <h3>融合算法：加权分数融合（Weighted Score Fusion）</h3>
 * <p>两条通道各自返回 topK 候选（带归一化分数 0~1），本类按配置权重加权合并：</p>
 * <pre>
 *   finalScore = vectorWeight × vectorSim + keywordWeight × keywordSim
 * </pre>
 * <p>同一 chunk 被两条通道同时命中时，两个分数相加（加权后），这正是我们想要的——
 * 「既语义相近又字面匹配」的块应该排最前。</p>
 *
 * <h3>为什么不用 RRF（Reciprocal Rank Fusion）</h3>
 * <p>RRF 只看排名不看分数（{@code 1/(k+rank)}），对「分数差距很大」的场景不敏感。
 * 本项目两路分数都在 0~1 且口径已统一（向量是余弦、trgm 也是相似度），
 * 直接用加权分数更能体现「有多相似」。RRF 更适合分数口径不一致的场景。
 * 这个取舍会在 Phase 5 作为实验项对比（见 {@code bc_ai_experiment} 表）。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class HybridRetriever {

    private final VectorChunkRepository chunkRepository;
    private final AiProperties aiProperties;

    public HybridRetriever(VectorChunkRepository chunkRepository, AiProperties aiProperties) {
        this.chunkRepository = chunkRepository;
        this.aiProperties = aiProperties;
    }

    /**
     * 执行混合检索
     *
     * @param queryVector  查询的向量（已由 embedding 服务生成）
     * @param queryText    查询原文（关键词通道用）
     * @param tenantId     租户编号
     * @param docIds       限定文档范围（null = 全库）
     * @return 融合后的排序结果
     */
    public RetrievalResult retrieve(float[] queryVector, String queryText, Long tenantId, List<Long> docIds) {
        AiProperties.Retrieval cfg = aiProperties.getRetrieval();
        long start = System.currentTimeMillis();

        // ---------- ① 双通道并行取候选 ----------
        // 注意：这里是串行调用，但 PG 侧的两次查询都很快（HNSW + GIN 各自走索引）。
        // 若将来候选池很大，可改为 CompletableFuture 并行。
        List<VectorChunkRepository.SearchHit> vectorHits = chunkRepository.searchByVector(
                queryVector, cfg.getVectorTopK(), tenantId, docIds);
        List<VectorChunkRepository.SearchHit> keywordHits = chunkRepository.searchByKeyword(
                queryText, cfg.getKeywordTopK(), tenantId, docIds);

        long searchElapsed = System.currentTimeMillis() - start;

        // ---------- ② 加权融合 ----------
        Map<Long, FusedHit> fusedMap = new LinkedHashMap<>();
        double vw = cfg.getVectorWeight() == null ? 0.7 : cfg.getVectorWeight();
        double kw = cfg.getKeywordWeight() == null ? 0.3 : cfg.getKeywordWeight();

        for (VectorChunkRepository.SearchHit hit : vectorHits) {
            FusedHit fused = fusedMap.computeIfAbsent(hit.getChunkId(),
                    id -> newFused(hit));
            // 【W7-P3 修正】余弦相似度原始范围是 [-1, 1]，必须先归一到 [0, 1] 再参与加权。
            //
            // 为什么必须归一（实测踩到）：mock/真实 embedding 都可能产出**负余弦**
            // （方向相反的向量）。若不归一，融合分可能为负 → ① 排序错乱；
            // ② 拒答判断（score < threshold）对负分必然触发，把「有点相关」的块也拒掉；
            // ③ 引用展示的「相关度 -0.02」对用户毫无意义。
            //
            // 归一公式：sim01 = (cos + 1) / 2，把 [-1,1] 线性映射到 [0,1]。
            double vectorSim01 = normalizeCosine(hit.getSimilarity());
            fused.setVectorScore(vectorSim01);
            fused.setFinalScore(fused.getFinalScore() + vw * vectorSim01);
        }
        for (VectorChunkRepository.SearchHit hit : keywordHits) {
            FusedHit fused = fusedMap.computeIfAbsent(hit.getChunkId(),
                    id -> newFused(hit));
            // trgm 的 similarity() 本身就在 [0,1]，无需归一
            double keywordSim = clamp01(hit.getSimilarity());
            fused.setKeywordScore(keywordSim);
            fused.setFinalScore(fused.getFinalScore() + kw * keywordSim);
        }

        List<FusedHit> fused = new ArrayList<>(fusedMap.values());
        fused.sort(Comparator.comparingDouble(FusedHit::getFinalScore).reversed());

        // ---------- ③ 截断到 finalTopK ----------
        int finalK = Math.min(cfg.getFinalTopK(), fused.size());
        List<FusedHit> top = new ArrayList<>(fused.subList(0, finalK));

        // ---------- ④ 相邻块扩展（可选） ----------
        // 为什么扩展：命中的块可能因为分块边界而缺上下文（比如答案的前半句在上一块）。
        // 代价：上下文变长、可能引入无关内容、token 成本上升。所以做成可配置（默认开）。
        if (Boolean.TRUE.equals(cfg.getNeighborExpand()) && !top.isEmpty()) {
            top = expandNeighbors(top, tenantId);
        }

        double topScore = top.isEmpty() ? 0.0 : top.get(0).getFinalScore();
        boolean rejected = topScore < cfg.getRejectThreshold();
        long totalElapsed = System.currentTimeMillis() - start;
        log.info("[retrieve][融合完成] vectorHits={} keywordHits={} fused={} final={} topScore={} rejected={} "
                        + "searchElapsed={}ms total={}ms",
                vectorHits.size(), keywordHits.size(), fused.size(), top.size(),
                String.format("%.4f", topScore), rejected, searchElapsed, totalElapsed);

        RetrievalResult result = new RetrievalResult();
        result.setHits(top);
        result.setTopScore(topScore);
        result.setRejected(rejected);
        result.setVectorHitCount(vectorHits.size());
        result.setKeywordHitCount(keywordHits.size());
        result.setElapsedMs(totalElapsed);
        return result;
    }

    /**
     * 相邻块扩展：给每个命中的块补上前后各一块
     *
     * <p>实现要点：扩展出来的块**继承原块的分数**（而不是 0），否则它们在排序中会掉到最后，
     * 组装上下文时顺序就乱了——上下文顺序对 LLM 理解很重要。</p>
     */
    private List<FusedHit> expandNeighbors(List<FusedHit> hits, Long tenantId) {
        Map<Long, FusedHit> expanded = new LinkedHashMap<>();
        for (FusedHit hit : hits) {
            int baseIndex = hit.getChunkIndex();
            List<VectorChunkRepository.SearchHit> neighbors = chunkRepository.findNeighborChunks(
                    hit.getDocId(), baseIndex, 1, tenantId);
            for (VectorChunkRepository.SearchHit nb : neighbors) {
                if (expanded.containsKey(nb.getChunkId())) {
                    continue;
                }
                FusedHit f = newFused(nb);
                // 扩展块继承原块的最终分数（乘 0.99 保证原块本身排在同分扩展块之前）
                f.setFinalScore(hit.getFinalScore() * 0.99);
                f.setNeighborExpanded(true);
                expanded.put(nb.getChunkId(), f);
            }
        }
        List<FusedHit> list = new ArrayList<>(expanded.values());
        list.sort(Comparator
                .comparingLong(FusedHit::getDocId)
                .thenComparingInt(FusedHit::getChunkIndex));
        return list;
    }

    private FusedHit newFused(VectorChunkRepository.SearchHit hit) {
        FusedHit fused = new FusedHit();
        fused.setChunkId(hit.getChunkId());
        fused.setDocId(hit.getDocId());
        fused.setChunkIndex(hit.getChunkIndex());
        fused.setContent(hit.getContent());
        fused.setVectorScore(0d);
        fused.setKeywordScore(0d);
        fused.setFinalScore(0d);
        fused.setNeighborExpanded(false);
        return fused;
    }

    /**
     * 余弦相似度 [-1,1] → [0,1]
     *
     * <p>为什么线性映射而不是直接截断负数（{@code max(0, cos)}）：
     * 截断会让「方向相反」（-1）与「正交」（0）都变成 0，丢失区分度；
     * 线性映射保留相对关系，且与 trgm 的 [0,1] 口径统一后加权才有意义。</p>
     */
    private static double normalizeCosine(Double cosine) {
        if (cosine == null) {
            return 0d;
        }
        double c = Math.max(-1d, Math.min(1d, cosine));
        return (c + 1d) / 2d;
    }

    /** 把分数夹到 [0,1] */
    private static double clamp01(Double score) {
        if (score == null) {
            return 0d;
        }
        return Math.max(0d, Math.min(1d, score));
    }

    /**
     * 融合后的命中项
     */
    @lombok.Data
    public static class FusedHit {
        private Long chunkId;
        private Long docId;
        private Integer chunkIndex;
        private String content;
        /** 向量通道分数（余弦，0~1，未加权） */
        private Double vectorScore;
        /** 关键词通道分数（trgm，0~1，未加权） */
        private Double keywordScore;
        /** 加权融合后的最终分数 */
        private Double finalScore;
        /** 是否由相邻块扩展而来（不是直接命中） */
        private Boolean neighborExpanded;
    }

    /**
     * 检索结果
     */
    @lombok.Data
    public static class RetrievalResult {
        private List<FusedHit> hits;
        /** 最高融合分数（用于拒答判断） */
        private Double topScore;
        /** 是否触发拒答（topScore < rejectThreshold） */
        private Boolean rejected;
        private Integer vectorHitCount;
        private Integer keywordHitCount;
        private Long elapsedMs;

        public boolean isEmpty() {
            return hits == null || hits.isEmpty();
        }
    }
}
