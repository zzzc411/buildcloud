package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF（Reciprocal Rank Fusion，倒数排名融合）
 *
 * <h3>为什么需要 RRF：加权分数融合的真实痛点</h3>
 * <p>W7/W8 实测发现（见 perf-interview-data §3）：</p>
 * <ul>
 *   <li>向量通道的余弦相似度通常在 **0.4~0.7**；</li>
 *   <li>关键词通道的 pg_trgm 相似度往往只有 **0.09、0.016、0.035**（短查询 vs 长段落天然低）；</li>
 *   <li>加权融合 {@code 0.7*v + 0.3*k} 下，关键词的贡献被压到 **0.027**，
 *       在排序中几乎没有影响——**混合检索形同虚设**。</li>
 * </ul>
 *
 * <h3>RRF 的核心思想：只看排名，不看分数</h3>
 * <pre>
 *   RRF_score(d) = Σ_i  w_i / (k + rank_i(d))
 *
 *   k    = 平滑常数（默认 60，来自原论文）
 *   rank = 文档在第 i 个通道里的排名（1-based）
 *   w_i  = 该通道的权重（可选，标准 RRF 里都是 1）
 * </pre>
 *
 * <p><b>为什么这样能解决问题</b>：两条通道即使分数口径完全不同，
 * 只要「排名」可比，融合就是公平的。向量排第 1 和关键词排第 1 贡献相同，
 * 不会被 trgm 的低分数拖累。</p>
 *
 * <h3>k=60 的由来（面试会问）</h3>
 * <p>来自 Cormack 等人的原论文经验值。k 越大，排名靠后的文档收益越平缓
 * （对「排在后面的也可能相关」更宽容）；k 越小，越强调头部排名。60 是在
 * TREC 数据集上实验得到的一个稳健折中值，对绝大多数场景不需要调。</p>
 *
 * <h3>RRF vs 加权融合：什么时候用哪个</h3>
 * <table>
 *   <tr><th>场景</th><th>推荐</th></tr>
 *   <tr><td>两通道分数口径一致（都归一化到 0~1 且分布相近）</td><td>加权融合（能表达"多相似"）</td></tr>
 *   <tr><td><b>分数口径差异大（本项目现状）</b></td><td><b>RRF</b></td></tr>
 *   <tr><td>通道数 &gt; 2</td><td>RRF（加权融合的权重难调）</td></tr>
 * </table>
 *
 * @author buildcloud
 */
@Slf4j
public class RrfFusion {

    /** 默认平滑常数（原论文经验值） */
    public static final int DEFAULT_K = 60;

    private final int k;
    private final double vectorWeight;
    private final double keywordWeight;

    public RrfFusion() {
        this(DEFAULT_K, 1.0, 1.0);
    }

    public RrfFusion(int k, double vectorWeight, double keywordWeight) {
        if (k <= 0) {
            throw new IllegalArgumentException("RRF 的 k 必须大于 0，实际 " + k);
        }
        this.k = k;
        this.vectorWeight = vectorWeight;
        this.keywordWeight = keywordWeight;
    }

    /**
     * 融合两路检索结果
     *
     * @param vectorHits  向量通道结果（已按相似度降序）
     * @param keywordHits 关键词通道结果（已按相似度降序）
     * @param topK        返回条数
     * @return 融合后按 RRF 分数降序的结果
     */
    public List<FusedHit> fuse(List<VectorChunkRepository.SearchHit> vectorHits,
                               List<VectorChunkRepository.SearchHit> keywordHits,
                               int topK) {
        Map<Long, FusedHit> accumulator = new LinkedHashMap<>();

        // ---------- 向量通道 ----------
        accumulate(accumulator, vectorHits, vectorWeight, true);
        // ---------- 关键词通道 ----------
        accumulate(accumulator, keywordHits, keywordWeight, false);

        List<FusedHit> fused = new ArrayList<>(accumulator.values());
        fused.sort(Comparator.comparingDouble(FusedHit::getRrfScore).reversed());
        if (fused.size() > topK) {
            fused = new ArrayList<>(fused.subList(0, topK));
        }
        log.debug("[fuse][RRF 完成] vector={} keyword={} fused={} k={}",
                vectorHits == null ? 0 : vectorHits.size(),
                keywordHits == null ? 0 : keywordHits.size(), fused.size(), k);
        return fused;
    }

    /**
     * 把一路结果累加进 RRF 分数表
     *
     * @param accumulator 累加器
     * @param hits        该通道的排序结果
     * @param weight      通道权重
     * @param isVector    是否向量通道（用于记录原始分数）
     */
    private void accumulate(Map<Long, FusedHit> accumulator,
                            List<VectorChunkRepository.SearchHit> hits,
                            double weight, boolean isVector) {
        if (hits == null || hits.isEmpty()) {
            return;
        }
        for (int i = 0; i < hits.size(); i++) {
            VectorChunkRepository.SearchHit hit = hits.get(i);
            int rank = i + 1;   // 1-based
            FusedHit f = accumulator.computeIfAbsent(hit.getChunkId(), id -> {
                FusedHit nf = new FusedHit();
                nf.setChunkId(hit.getChunkId());
                nf.setDocId(hit.getDocId());
                nf.setChunkIndex(hit.getChunkIndex());
                nf.setContent(hit.getContent());
                nf.setRrfScore(0d);
                nf.setVectorRank(-1);
                nf.setKeywordRank(-1);
                nf.setVectorScore(0d);
                nf.setKeywordScore(0d);
                return nf;
            });
            // RRF 核心公式
            f.setRrfScore(f.getRrfScore() + weight / (k + rank));
            if (isVector) {
                f.setVectorRank(rank);
                f.setVectorScore(hit.getSimilarity() == null ? 0 : hit.getSimilarity());
            } else {
                f.setKeywordRank(rank);
                f.setKeywordScore(hit.getSimilarity() == null ? 0 : hit.getSimilarity());
            }
        }
    }

    /**
     * 转换为通用的 {@link HybridRetriever.FusedHit}（便于上层统一处理引用/组装）
     *
     * @param rrfHits RRF 结果
     * @return 通用结构
     */
    public static List<HybridRetriever.FusedHit> toFusedHits(List<FusedHit> rrfHits) {
        List<HybridRetriever.FusedHit> result = new ArrayList<>();
        for (FusedHit r : rrfHits) {
            HybridRetriever.FusedHit f = new HybridRetriever.FusedHit();
            f.setChunkId(r.getChunkId());
            f.setDocId(r.getDocId());
            f.setChunkIndex(r.getChunkIndex());
            f.setContent(r.getContent());
            f.setVectorScore(r.getVectorScore());
            f.setKeywordScore(r.getKeywordScore());
            // RRF 分数范围约 (0, 2/(k+1)]，与加权融合的 0~1 不同。
            // 上层若用 finalScore 做阈值判断，需要注意口径差异——这里保持原值不做归一，
            // 避免"看起来归一了但其实改变了相对关系"。
            f.setFinalScore(r.getRrfScore());
            f.setNeighborExpanded(false);
            result.add(f);
        }
        return result;
    }

    /**
     * RRF 融合结果
     */
    @lombok.Data
    public static class FusedHit {
        private Long chunkId;
        private Long docId;
        private Integer chunkIndex;
        private String content;
        /** RRF 分数（约 0~2/(k+1)） */
        private Double rrfScore;
        /** 在向量通道的排名（-1 = 未命中） */
        private Integer vectorRank;
        /** 在关键词通道的排名（-1 = 未命中） */
        private Integer keywordRank;
        /** 向量原始分数 */
        private Double vectorScore;
        /** 关键词原始分数 */
        private Double keywordScore;
    }
}
