package com.buildcloud.ai.service.embedding;

import java.util.List;

/**
 * 文本向量化服务（Embedding）
 *
 * <h3>为什么定义接口而不是直接调 HTTP</h3>
 * <ol>
 *   <li><b>可测性</b>：单测必须有确定性——真调百炼 API 既慢又花钱，还受网络抖动影响。
 *       接口化后 mock 实现可以返回稳定向量，让「分块→向量化→入库」管道能被断言；</li>
 *   <li><b>可切换</b>：D19 要求供应商可动态切换。接口是切换点，实现类通过配置选；
 *       将来接入别的 embedding（本地 BGE、OpenAI）只需加一个实现；</li>
 *   <li><b>选型实验</b>：Phase 5 要对比不同 embedding 模型的召回率，同一接口下换实现即可。</li>
 * </ol>
 *
 * <h3>批量语义（重要契约）</h3>
 * <p>百炼 embedding 接口**单次最多 20 行**，所以本接口一次只接收一批文本，
 * 由调用方（{@link com.buildcloud.ai.service.doc.DocumentVectorizeService}）负责分批。
 * 返回的 list **顺序与入参严格对应**——调用方按 index 关联 chunk，顺序错位会导致
 * 「A 的内容配上 B 的向量」这种难以察觉的数据污染。</p>
 *
 * @author buildcloud
 */
public interface EmbeddingService {

    /**
     * 批量向量化
     *
     * @param texts 待向量化的文本列表（**不可为空列表**，单批不超过模型限制）
     * @return 与入参**顺序一一对应**的向量列表；每个向量维度等于 {@link #dimension()}
     * @throws IllegalArgumentException texts 为空或超过实现类的单批上限
     */
    List<float[]> embedBatch(List<String> texts);

    /**
     * 单条向量化（内部转调 {@link #embedBatch(List)}）
     *
     * @param text 待向量化文本
     * @return 向量
     */
    default float[] embed(String text) {
        List<float[]> result = embedBatch(List.of(text));
        return result.isEmpty() ? new float[0] : result.get(0);
    }

    /**
     * 向量维度（必须与 PG 表 `bc_ai_chunk.embedding` 的 `vector(N)` 一致）
     *
     * @return 维度
     */
    int dimension();

    /**
     * 当前生效的模型名（写入 `bc_ai_doc.embedding_model`，用于识别「哪些文档需要重建向量」）
     *
     * @return 模型名
     */
    String modelName();

    /**
     * 单批最大条数（百炼为 20；mock 无限制但保持一致以便测试真实批处理逻辑）
     *
     * @return 批次上限
     */
    int batchLimit();
}
