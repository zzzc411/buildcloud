package com.buildcloud.ai.service.embedding;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mock 向量化实现单测（W7-P2）
 *
 * <p>重点验证 <b>mock 具备真实的语义近似性</b>——这是它能用来验证检索管道的前提。
 * 如果 mock 返回随机向量，"检索能跑通"就只是证明了代码不报错，没证明算得对。</p>
 *
 * @author buildcloud
 */
public class MockEmbeddingServiceTest {

    private final MockEmbeddingService service = new MockEmbeddingService();

    @Test
    @DisplayName("维度与模型名符合约定（1024 维，与 PG 表 vector(1024) 一致）")
    public void testDimensionAndModelName() {
        assertEquals(1024, service.dimension(), "维度必须是 1024（与表结构一致）");
        assertEquals("mock-ngram-hash-1024", service.modelName());
        assertEquals(20, service.batchLimit(), "批上限对齐百炼的 20，让分批逻辑走同一路径");
    }

    @Test
    @DisplayName("确定性：同一文本两次向量化结果完全相同")
    public void testDeterministic() {
        String text = "材料进场必须核验合格证与检验报告。";
        float[] v1 = service.embed(text);
        float[] v2 = service.embed(text);
        assertArrayEquals(v1, v2, "同一文本必须产生完全相同的向量（否则测试不可复现）");
    }

    @Test
    @DisplayName("L2 归一化：向量模长约为 1（与真实 embedding 口径一致）")
    public void testNormalized() {
        float[] v = service.embed("这是用于验证向量归一化的中文文本内容。");
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        assertEquals(1.0, Math.sqrt(norm), 0.01, "向量应已 L2 归一化");
    }

    @Test
    @DisplayName("<b>语义近似性</b>：相似文本的余弦相似度显著高于无关文本")
    public void testSemanticSimilarity() {
        float[] base = service.embed("材料进场必须核验合格证与检验报告");
        float[] similar = service.embed("材料进场应当核验合格证和检验报告");
        float[] unrelated = service.embed("项目进度款支付需要监理单位签字确认");

        double simSimilar = cosine(base, similar);
        double simUnrelated = cosine(base, unrelated);

        assertTrue(simSimilar > simUnrelated,
                "相似文本相似度(" + simSimilar + ") 应高于无关文本(" + simUnrelated + ")");
        assertTrue(simSimilar > 0.5,
                "高度相似的文本相似度应 > 0.5，实际 " + simSimilar);
        assertTrue(simUnrelated < 0.3,
                "无关文本相似度应较低，实际 " + simUnrelated);
    }

    @Test
    @DisplayName("相同文本余弦相似度为 1（自比较的基准点）")
    public void testSelfSimilarity() {
        float[] v = service.embed("验收标准按国家标准执行");
        assertEquals(1.0, cosine(v, v), 0.0001);
    }

    @Test
    @DisplayName("批量顺序：返回顺序与入参严格对应（错位会导致内容与向量错配）")
    public void testBatchOrderPreserved() {
        String a = "第一条关于材料验收的规定";
        String b = "第二条关于安全文明施工的规定";
        List<float[]> batch = service.embedBatch(List.of(a, b));

        assertEquals(2, batch.size());
        assertArrayEquals(service.embed(a), batch.get(0), "第 0 条必须是 a 的向量");
        assertArrayEquals(service.embed(b), batch.get(1), "第 1 条必须是 b 的向量");
        // 两者的向量不应相同
        assertNotEquals(cosine(batch.get(0), batch.get(1)), 1.0, 0.001);
    }

    @Test
    @DisplayName("空入参：抛异常而不是返回空（避免调用方误以为成功）")
    public void testEmptyInputRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.embedBatch(null));
        assertThrows(IllegalArgumentException.class, () -> service.embedBatch(List.of()));
    }

    @Test
    @DisplayName("空文本：返回零向量（余弦相似度无定义，上游应拦截）")
    public void testEmptyTextReturnsZeroVector() {
        float[] v = service.embed("   ");
        assertEquals(1024, v.length);
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        assertEquals(0.0, norm, 0.0001, "空文本应返回零向量");
    }

    // ============================================================ 辅助

    private double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
