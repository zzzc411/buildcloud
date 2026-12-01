package com.buildcloud.ai.service.retrieval;

import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RRF 融合单测（W8，plan-sp-rag-optimization E5）
 *
 * <p>验证三件事：公式正确、低分通道不被淹没、双通道命中有加成。
 * 第三条是本项目引入 RRF 的**核心动机**（见 perf-interview-data §3 的实测分数差异）。</p>
 *
 * @author buildcloud
 */
public class RrfFusionTest {

    @Test
    @DisplayName("公式正确：单通道 rank=1 的 RRF 分数 = w/(k+1)")
    public void testFormula() {
        // k=60, w=1.0 → rank1 得分 = 1/61 ≈ 0.016393
        RrfFusion fusion = new RrfFusion(60, 1.0, 1.0);
        List<VectorChunkRepository.SearchHit> vectorHits = List.of(hit(1L, "内容A", 0.9));

        List<RrfFusion.FusedHit> fused = fusion.fuse(vectorHits, List.of(), 10);

        assertEquals(1, fused.size());
        double expected = 1.0 / (60 + 1);
        assertEquals(expected, fused.get(0).getRrfScore(), 1e-9,
                "rank=1 的 RRF 分数应为 w/(k+1)");
        assertEquals(1, fused.get(0).getVectorRank());
        assertEquals(-1, fused.get(0).getKeywordRank(), "关键词未命中应为 -1");
    }

    @Test
    @DisplayName("<b>核心价值</b>：低分数的关键词通道仍能与向量通道平等参与排序")
    public void testLowScoreChannelStillContributes() {
        RrfFusion fusion = new RrfFusion(60, 1.0, 1.0);

        // 向量通道：A 排第1（分数 0.65），B 排第2（分数 0.60）
        List<VectorChunkRepository.SearchHit> vectorHits = List.of(
                hit(1L, "A内容", 0.65),
                hit(2L, "B内容", 0.60));
        // 关键词通道：B 排第1（分数只有 0.09！），A 未命中
        List<VectorChunkRepository.SearchHit> keywordHits = List.of(
                hit(2L, "B内容", 0.09));

        List<RrfFusion.FusedHit> fused = fusion.fuse(vectorHits, keywordHits, 10);

        // B 同时在两通道命中 → RRF 分数 = 1/62 + 1/61，应超过只在向量排第1的 A（1/61）
        RrfFusion.FusedHit b = fused.stream().filter(f -> f.getChunkId() == 2L).findFirst().orElseThrow();
        RrfFusion.FusedHit a = fused.stream().filter(f -> f.getChunkId() == 1L).findFirst().orElseThrow();

        assertTrue(b.getRrfScore() > a.getRrfScore(),
                String.format("双通道命中的 B(%.6f) 应超过单通道的 A(%.6f)——"
                        + "这是 RRF 相比加权融合的核心优势", b.getRrfScore(), a.getRrfScore()));
        assertEquals(2L, fused.get(0).getChunkId(), "B（id=2）应排第一——双通道命中的加成");

        // 对比：加权融合下 B 反而**排不过** A —— 这正是本项目引入 RRF 的动机
        //   A = 0.7 × 0.65 = 0.4550        （只在向量通道，但向量分数高）
        //   B = 0.7 × 0.60 + 0.3 × 0.09 = 0.4470  （双通道命中，但 trgm 分数太低）
        // → B 明明被两条通道同时认可，加权融合却让它排在 A 后面，因为 0.3 × 0.09 贡献几乎为零。
        double weightedA = 0.7 * 0.65;
        double weightedB = 0.7 * 0.60 + 0.3 * 0.09;
        assertTrue(weightedA > weightedB,
                String.format("加权融合下 A(%.4f) 应压过 B(%.4f)——B 虽双通道命中却因 trgm 分数低被埋没",
                        weightedA, weightedB));
        System.out.printf("[对比] 加权融合: A=%.4f B=%.4f（B 仅高 %.4f）%n", weightedA, weightedB, weightedB - weightedA);
        System.out.printf("[对比] RRF     : A=%.6f B=%.6f（B 高 %.6f）%n",
                a.getRrfScore(), b.getRrfScore(), b.getRrfScore() - a.getRrfScore());
    }

    @Test
    @DisplayName("排序正确：双通道都排第1 > 单通道第1 > 单通道第2")
    public void testOrdering() {
        RrfFusion fusion = new RrfFusion(60, 1.0, 1.0);
        List<VectorChunkRepository.SearchHit> vectorHits = List.of(
                hit(1L, "只向量第1", 0.9),
                hit(2L, "双通道第1", 0.8));
        List<VectorChunkRepository.SearchHit> keywordHits = List.of(
                hit(2L, "双通道第1", 0.5),
                hit(3L, "只关键词第2", 0.3));

        List<RrfFusion.FusedHit> fused = fusion.fuse(vectorHits, keywordHits, 10);

        assertEquals(2L, fused.get(0).getChunkId(), "双通道第1 应排最前");
        assertEquals(1L, fused.get(1).getChunkId(), "单通道第1 排第二");
        assertEquals(3L, fused.get(2).getChunkId(), "单通道第2 排最后");
    }

    @Test
    @DisplayName("topK 截断生效")
    public void testTopKTruncation() {
        RrfFusion fusion = new RrfFusion(60, 1.0, 1.0);
        List<VectorChunkRepository.SearchHit> hits = List.of(
                hit(1L, "1", 0.9), hit(2L, "2", 0.8), hit(3L, "3", 0.7),
                hit(4L, "4", 0.6), hit(5L, "5", 0.5));
        List<RrfFusion.FusedHit> fused = fusion.fuse(hits, List.of(), 3);
        assertEquals(3, fused.size(), "应只返回 topK 条");
    }

    @Test
    @DisplayName("空输入：任一路为空时不报错")
    public void testEmptyInputs() {
        RrfFusion fusion = new RrfFusion(60, 1.0, 1.0);
        assertTrue(fusion.fuse(List.of(), List.of(), 10).isEmpty());
        assertTrue(fusion.fuse(null, null, 10).isEmpty());
        // 单路有结果
        assertFalse(fusion.fuse(List.of(hit(1L, "x", 0.5)), null, 10).isEmpty());
    }

    @Test
    @DisplayName("权重生效：降低关键词权重后其影响减弱")
    public void testWeightEffect() {
        List<VectorChunkRepository.SearchHit> v = List.of(hit(1L, "向量第1", 0.9));
        List<VectorChunkRepository.SearchHit> kw = List.of(hit(2L, "关键词第1", 0.5));

        // 权重相等
        RrfFusion equal = new RrfFusion(60, 1.0, 1.0);
        double s1 = equal.fuse(v, kw, 10).stream()
                .filter(f -> f.getChunkId() == 2L).findFirst().orElseThrow().getRrfScore();

        // 关键词权重降低
        RrfFusion lowKw = new RrfFusion(60, 1.0, 0.1);
        double s2 = lowKw.fuse(v, kw, 10).stream()
                .filter(f -> f.getChunkId() == 2L).findFirst().orElseThrow().getRrfScore();

        assertTrue(s1 > s2, "降低关键词权重后，关键词命中的分数应下降");
    }

    @Test
    @DisplayName("参数校验：k <= 0 报错")
    public void testInvalidK() {
        assertThrows(IllegalArgumentException.class, () -> new RrfFusion(0, 1.0, 1.0));
        assertThrows(IllegalArgumentException.class, () -> new RrfFusion(-1, 1.0, 1.0));
    }

    private VectorChunkRepository.SearchHit hit(Long id, String content, double score) {
        VectorChunkRepository.SearchHit h = new VectorChunkRepository.SearchHit();
        h.setChunkId(id);
        h.setDocId(100L);
        h.setChunkIndex(id.intValue());
        h.setContent(content);
        h.setSimilarity(score);
        return h;
    }
}
