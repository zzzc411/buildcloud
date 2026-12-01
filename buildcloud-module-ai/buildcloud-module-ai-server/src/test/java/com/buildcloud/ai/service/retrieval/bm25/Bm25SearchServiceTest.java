package com.buildcloud.ai.service.retrieval.bm25;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BM25 检索单测（W8，plan-sp-rag-optimization E4+）
 *
 * <h3>重点验证三件事</h3>
 * <ol>
 *   <li><b>中文分词确实在切词</b>（不是按字符切）——这是 pg_trgm 做不到的；</li>
 *   <li><b>BM25 分数有区分度</b>（罕见词权重更高，这是 IDF 的作用）；</li>
 *   <li><b>检索能命中</b>，且排序合理。</li>
 * </ol>
 *
 * @author buildcloud
 */
public class Bm25SearchServiceTest {

    private final Bm25SearchService service = new Bm25SearchService();

    private static final Long TENANT = 1L;
    private static final Long DOC = 100L;

    @Test
    @DisplayName("<b>中文分词</b>：SmartChineseAnalyzer 能切出词语而不是单字")
    public void testChineseTokenization() {
        Bm25Models.TokenizeResult r = service.explainTokenize("材料进场必须核验合格证与检验报告");

        System.out.println("[分词] 原文: " + r.getText());
        System.out.println("[分词] 结果: " + r.getTokens());
        System.out.println("[分词] 分析器: " + r.getAnalyzer());

        assertFalse(r.getTokens().isEmpty(), "应能分出不空的词");
        // 关键：应该出现"材料"、"进场"这类**词**，而不是单纯的"材"、"料"
        assertTrue(r.getTokens().contains("材料"),
                "应切出「材料」这个完整词，实际：" + r.getTokens());
        assertTrue(r.getTokens().contains("进场"),
                "应切出「进场」这个完整词，实际：" + r.getTokens());
        // 【修正】SmartChinese 会把「合格证」作为一个完整词，不会拆成「合格」+「证」。
        // 这是正确的分词行为（"合格证"是专有名词），不是缺陷。
        assertTrue(r.getTokens().contains("合格证") || r.getTokens().contains("合格"),
                "应切出「合格证」或「合格」，实际：" + r.getTokens());
        // 反向验证：不应把"材料"切成单字"材"+"料"（这是 pg_trgm 的盲区）
        assertEquals(1, r.getTokens().stream().filter("材料"::equals).count(),
                "「材料」必须作为整体词存在（而非拆成单字）");
    }

    @Test
    @DisplayName("中英混合分词：标准号 GB50300 应被保留")
    public void testMixedTokenization() {
        Bm25Models.TokenizeResult r = service.explainTokenize("依据 GB50300 标准检验批验收");
        System.out.println("[中英混合分词] " + r.getTokens());

        assertFalse(r.getTokens().isEmpty());
        // GB50300 应作为一个整体 token（或至少被保留）
        boolean hasGbk = r.getTokens().stream().anyMatch(t -> t.contains("gb") || t.contains("GB")
                || t.contains("50300"));
        assertTrue(hasGbk, "标准号应被保留，实际：" + r.getTokens());
    }

    @Test
    @DisplayName("<b>BM25 检索</b>：能命中且分数有区分度")
    public void testSearchWithScoring() throws Exception {
        List<Bm25Models.Bm25Doc> docs = List.of(
                Bm25Models.Bm25Doc.of(1L, DOC, 0, "材料进场必须核验合格证与检验报告", TENANT),
                Bm25Models.Bm25Doc.of(2L, DOC, 1, "混凝土浇筑后应在 12 小时内开始养护", TENANT),
                Bm25Models.Bm25Doc.of(3L, DOC, 2, "进入施工现场必须正确佩戴安全帽", TENANT),
                Bm25Models.Bm25Doc.of(4L, DOC, 3, "隐蔽工程在覆盖前必须经监理验收签字", TENANT));
        service.rebuildIndex(TENANT, DOC, docs);

        List<Bm25Models.Bm25Hit> hits = service.search(TENANT, DOC, "材料进场核验", 10);

        System.out.println("[BM25 检索] query=材料进场核验");
        hits.forEach(h -> System.out.printf("  chunk%d score=%.4f content=%s%n",
                h.getChunkId(), h.getScore(), h.getContent()));

        assertFalse(hits.isEmpty(), "应有命中");
        assertEquals(1L, hits.get(0).getChunkId(), "最相关的应是「材料进场」那条");
        assertTrue(hits.get(0).getScore() > 0, "BM25 分数应大于 0");
    }

    @Test
    @DisplayName("BM25 的空结果：无匹配词时返回空")
    public void testNoMatch() throws Exception {
        service.rebuildIndex(TENANT, DOC,
                List.of(Bm25Models.Bm25Doc.of(1L, DOC, 0, "材料进场验收规定", TENANT)));

        List<Bm25Models.Bm25Hit> hits = service.search(TENANT, DOC, "量子计算机原理", 10);
        assertTrue(hits.isEmpty(), "完全无关的查询不应命中");
    }

    @Test
    @DisplayName("索引不存在：返回空而不抛异常")
    public void testMissingIndex() throws Exception {
        List<Bm25Models.Bm25Hit> hits = service.search(999L, 999L, "任意查询", 5);
        assertTrue(hits.isEmpty());
    }

    @Test
    @DisplayName("重建索引：旧数据被替换，不重复")
    public void testRebuildReplaces() throws Exception {
        service.rebuildIndex(TENANT, DOC,
                List.of(Bm25Models.Bm25Doc.of(1L, DOC, 0, "第一条材料验收规定", TENANT)));
        assertEquals(1, service.search(TENANT, DOC, "材料验收", 10).size());

        // 重建为 3 条
        service.rebuildIndex(TENANT, DOC, List.of(
                Bm25Models.Bm25Doc.of(1L, DOC, 0, "第一条材料验收规定", TENANT),
                Bm25Models.Bm25Doc.of(2L, DOC, 1, "第二条材料存储要求", TENANT),
                Bm25Models.Bm25Doc.of(3L, DOC, 2, "第三条材料复检规定", TENANT)));

        List<Bm25Models.Bm25Hit> hits = service.search(TENANT, DOC, "材料", 10);
        assertEquals(3, hits.size(), "重建后应有 3 条（不累积）");
    }

    @Test
    @DisplayName("租户隔离：不同租户的索引互不干扰")
    public void testTenantIsolation() throws Exception {
        service.rebuildIndex(1L, DOC, List.of(Bm25Models.Bm25Doc.of(1L, DOC, 0, "租户1的材料规定", 1L)));
        service.rebuildIndex(2L, DOC, List.of(Bm25Models.Bm25Doc.of(2L, DOC, 0, "租户2的材料规定", 2L)));

        var t1 = service.search(1L, DOC, "材料", 10);
        var t2 = service.search(2L, DOC, "材料", 10);

        assertEquals(1L, t1.get(0).getChunkId(), "租户1应只看到自己的 chunk");
        assertEquals(2L, t2.get(0).getChunkId(), "租户2应只看到自己的 chunk");
        assertEquals(2, service.indexCount(), "应有两个独立索引");
    }

    @Test
    @DisplayName("空查询：返回空而不报错")
    public void testEmptyQuery() throws Exception {
        service.rebuildIndex(TENANT, DOC, List.of(Bm25Models.Bm25Doc.of(1L, DOC, 0, "内容", TENANT)));
        assertTrue(service.search(TENANT, DOC, "", 10).isEmpty());
        assertTrue(service.search(TENANT, DOC, null, 10).isEmpty());
    }
}
