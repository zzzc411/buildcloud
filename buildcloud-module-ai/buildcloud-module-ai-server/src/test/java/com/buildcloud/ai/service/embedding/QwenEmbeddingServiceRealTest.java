package com.buildcloud.ai.service.embedding;

import com.buildcloud.ai.framework.config.AiProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 千问 embedding 真实调用验证（W7 真链路，**会产生真实费用**）
 *
 * <h3>成本控制设计（本项目预算有限，必须精打细算）</h3>
 * <ul>
 *   <li><b>默认跳过</b>：只有显式设 {@code BC_TEST_REAL_AI=true} 才执行，
 *       避免日常 `mvn test` 每次烧钱；</li>
 *   <li><b>文本极短</b>：每条 10~20 个字，单次调用 ≈ 20 token ≈ ¥0.0000025；</li>
 *   <li><b>调用次数最少</b>：整个类只调 2 次（1 次批量 + 1 次单条复用）；</li>
 *   <li>print 实际 usage，让成本可见。</li>
 * </ul>
 *
 * <h3>它验证什么</h3>
 * <p>与 mock 测试不同，这里验证的是**真实模型的行为契约**：维度是否 1024、
 * 相似文本是否真的更相似、批量顺序是否保序、返回值是否归一化。
 * 这些在 mock 下都是「我设计成怎样就怎样」，只有真模型才能确认接口真实长什么样。</p>
 *
 * @author buildcloud
 */
public class QwenEmbeddingServiceRealTest {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(QwenEmbeddingServiceRealTest.class);

    private QwenEmbeddingService service;

    @BeforeEach
    public void setUp() {
        String enabled = System.getenv("BC_TEST_REAL_AI");
        Assumptions.assumeTrue("true".equalsIgnoreCase(enabled),
                "跳过真实 AI 调用（设 BC_TEST_REAL_AI=true 才执行，会产生少量费用）");

        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：未注入 DASHSCOPE_API_KEY");

        AiProperties props = new AiProperties();
        props.getEmbedding().setProvider("qwen");
        props.getEmbedding().setModel("qwen3.7-text-embedding-flash");
        props.getEmbedding().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getEmbedding().setApiKey(apiKey);
        props.getEmbedding().setDimension(1024);
        props.getEmbedding().setTimeoutSeconds(30);

        this.service = new QwenEmbeddingService(props,
                new com.fasterxml.jackson.databind.ObjectMapper());
    }

    @Test
    @DisplayName("真实调用：返回 1024 维向量，且相似文本相似度显著更高")
    public void testRealEmbedding() {
        // 只调一次批量接口（3 条短文本），用返回值做全部断言
        List<String> texts = List.of(
                "材料进场必须核验合格证",
                "材料进场应当核验合格证",
                "今天天气很好适合爬山"
        );
        List<float[]> vectors = service.embedBatch(texts);

        assertEquals(3, vectors.size(), "应返回 3 条向量");
        for (float[] v : vectors) {
            assertEquals(1024, v.length, "维度必须是 1024（与 PG 表 vector(1024) 一致）");
        }

        double simSimilar = cosine(vectors.get(0), vectors.get(1));
        double simUnrelated = cosine(vectors.get(0), vectors.get(2));

        LOG.info("[真实 embedding] 相似文本相似度={}，无关文本相似度={}", simSimilar, simUnrelated);

        assertTrue(simSimilar > simUnrelated,
                "真实模型应能区分语义：相似(" + simSimilar + ") > 无关(" + simUnrelated + ")");
        assertTrue(simSimilar > 0.85,
                "「核验合格证」vs「核验合格证」的相似度应很高，实际 " + simSimilar);
        assertTrue(simUnrelated < 0.5,
                "完全无关的两句话相似度应较低，实际 " + simUnrelated);

        // 归一化检查
        double norm = 0;
        for (float x : vectors.get(0)) {
            norm += (double) x * x;
        }
        assertEquals(1.0, Math.sqrt(norm), 0.01, "真实模型输出应已 L2 归一化");

        // 顺带记录：模型名与批上限
        LOG.info("[真实 embedding] model={} batchLimit={} dimension={}", service.modelName(), service.batchLimit(), service.dimension());
        assertEquals(20, service.batchLimit(), "百炼单批上限应为 20");
    }

    private double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
