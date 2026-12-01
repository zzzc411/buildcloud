package com.buildcloud.ai.service.embedding;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Mock 向量化实现（本地开发 / 单测用，**不调外部 API、不花钱**）
 *
 * <h3>为什么 mock 不能返回全零或纯随机向量</h3>
 * <p>如果返回全零，任何两条文本的余弦相似度都是 NaN/1，检索断言毫无意义；如果返回纯随机，
 * 「相同/相似文本应该有高相似度」这个 RAG 最基本的性质就无法验证，测试会变成「只证明能跑通，
 * 不证明算得对」。</p>
 *
 * <p><b>因此本实现用「字符 n-gram 哈希投影」生成向量</b>：</p>
 * <ol>
 *   <li>对文本做 2-gram 切分（中文场景下 2 字组合能反映语义片段）；</li>
 *   <li>每个 gram 用 MD5 哈希映射到若干个维度下标，并累加权重（类似 feature hashing）；</li>
 *   <li>L2 归一化（与真实 embedding 的余弦口径一致）。</li>
 * </ol>
 * <p>这样构造出的向量具备<b>真正的语义近似性</b>：相同文本 → 完全相同向量；
 * 「材料验收规范」与「材料验收标准」→ 高度相似（共享「材料」「验收」等 gram）；
 * 无关文本 → 相似度接近 0。用它跑通检索管道，验证的算法逻辑与真实 embedding 一致。</p>
 *
 * <h3>为什么它不能替代真实 embedding 做评测</h3>
 * <p>它是**字面匹配**而非语义理解：同义词（「混凝土」vs「砼」）不会相似，跨语言映射不存在。
 * 所以 Phase 5 的 20 条评测必须用真实模型跑，mock 只用于管道正确性验证。这一点必须写进实验记录，
 * 否则评测数字会虚高。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "buildcloud.ai.embedding", name = "provider",
        havingValue = "mock", matchIfMissing = false)
public class MockEmbeddingService implements EmbeddingService {

    /** 与 PG 表 vector(1024) 保持一致；真实模型默认也是 1024 */
    private static final int DIMENSION = 1024;

    /** 每个 2-gram 投影到多少个维度（越大越稠密，区分度越好，但计算越慢） */
    private static final int PROJECTIONS_PER_GRAM = 4;

    /** 2-gram 切分窗口 */
    private static final int NGRAM = 2;

    public MockEmbeddingService() {
        log.info("[MockEmbeddingService][已启用 mock 向量化：dimension={}，"
                + "本实现仅用于管道验证，评测必须切真实模型]", DIMENSION);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            throw new IllegalArgumentException("embedBatch 入参不能为空");
        }
        List<float[]> result = new ArrayList<>(texts.size());
        for (String text : texts) {
            result.add(embedOne(text));
        }
        return result;
    }

    /**
     * 单条文本 → 归一化向量（字符 n-gram 哈希投影 + L2 归一化）
     */
    private float[] embedOne(String text) {
        float[] vector = new float[DIMENSION];
        String normalized = text == null ? "" : text.trim();
        if (normalized.isEmpty()) {
            // 空文本返回零向量：余弦相似度无定义，调用方应在上游拦住空块
            return vector;
        }

        int length = normalized.length();
        for (int i = 0; i + NGRAM <= length; i++) {
            String gram = normalized.substring(i, i + NGRAM);
            // 每个 gram 投影到多个维度，降低哈希碰撞带来的偏差
            for (int p = 0; p < PROJECTIONS_PER_GRAM; p++) {
                int dimIndex = Math.floorMod(hash(gram + "#" + p), DIMENSION);
                // 符号位：同样的 gram 在不同投影上权重符号不同，减少系统性偏置
                float sign = (hash(gram + "@" + p) & 1) == 0 ? 1.0f : -1.0f;
                vector[dimIndex] += sign;
            }
        }

        // L2 归一化：让余弦相似度只反映方向，不受文本长度影响
        // （真实 embedding 模型输出的向量本身就是归一化的，这里对齐同一口径）
        double norm = 0.0;
        for (float v : vector) {
            norm += (double) v * v;
        }
        if (norm > 0) {
            float inv = (float) (1.0 / Math.sqrt(norm));
            for (int i = 0; i < vector.length; i++) {
                vector[i] *= inv;
            }
        }
        return vector;
    }

    /**
     * 稳定的字符串哈希（用 MD5 保证跨 JVM 运行一致，避免 String.hashCode 的版本差异影响测试）
     */
    private int hash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            // 取前 4 字节拼成 int
            return ((digest[0] & 0xFF) << 24)
                    | ((digest[1] & 0xFF) << 16)
                    | ((digest[2] & 0xFF) << 8)
                    | (digest[3] & 0xFF);
        } catch (Exception e) {
            // MD5 必然存在；真出现则退回字符串哈希，保证不因哈希失败而中断
            return s.hashCode();
        }
    }

    @Override
    public int dimension() {
        return DIMENSION;
    }

    @Override
    public String modelName() {
        return "mock-ngram-hash-1024";
    }

    @Override
    public int batchLimit() {
        // 与百炼保持一致，让分批逻辑在 mock 下走同一条路径
        return 20;
    }
}
