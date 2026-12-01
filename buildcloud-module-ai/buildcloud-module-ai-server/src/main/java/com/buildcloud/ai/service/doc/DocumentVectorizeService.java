package com.buildcloud.ai.service.doc;

import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.doc.chunk.TextChunker;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.embedding.EmbeddingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 文档向量化管道（解析 → 分块 → 向量化 → 入库）
 *
 * <h3>管道设计：为什么分成四步而不是一个大方法</h3>
 * <p>每一步都可能失败、都需要单独测试、都要能单看指标：</p>
 * <ol>
 *   <li><b>解析</b>（{@link DocumentTextParser}）：失败原因多样（格式不支持/扫描件/加密）；</li>
 *   <li><b>分块</b>（{@link TextChunker}）：参数是实验变量，必须能独立跑对比；</li>
 *   <li><b>向量化</b>（{@link EmbeddingService}）：外部 API，有成本、有限流、要分批；</li>
 *   <li><b>入库</b>（{@link VectorChunkRepository}）：批量写 + 幂等替换。</li>
 * </ol>
 *
 * <h3>为什么向量化要分批</h3>
 * <p>百炼 embedding 单次最多 20 行。一个 500 页的文档可能有几千个 chunk，
 * 必须按 {@link EmbeddingService#batchLimit()} 分批调用。本类**统一控制批大小**，
 * 并在日志里记录每批耗时——这是 Phase 5 调参（batchSize 影响成本与延迟）的观测点。</p>
 *
 * <h3>幂等：同一文档重复解析</h3>
 * <p>{@code VectorChunkRepository#replaceChunks} 会**先删该文档的旧块再插新块**，
 * 所以重复解析不会产生重复 chunk。这是「重新解析」按钮能安全点击的前提。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class DocumentVectorizeService {

    /** chunk id 生成：与 docId 组合的单调序列（保证同一文档内不冲突，且全局唯一） */
    private static final AtomicLong CHUNK_ID_SEQ = new AtomicLong(System.currentTimeMillis());

    private final DocumentTextParser textParser;
    private final EmbeddingService embeddingService;
    private final VectorChunkRepository chunkRepository;
    private final AiProperties aiProperties;

    public DocumentVectorizeService(DocumentTextParser textParser,
                                    EmbeddingService embeddingService,
                                    VectorChunkRepository chunkRepository,
                                    AiProperties aiProperties) {
        this.textParser = textParser;
        this.embeddingService = embeddingService;
        this.chunkRepository = chunkRepository;
        this.aiProperties = aiProperties;
    }

    /**
     * 完整管道：文件字节 → 分块入库
     *
     * @param docId     文档编号（MySQL 侧 bc_ai_doc.id）
     * @param fileName  原始文件名
     * @param content   文件字节
     * @param tenantId  租户编号
     * @return 处理结果（含分块数、字符数、耗时）
     */
    public VectorizeResult vectorize(Long docId, String fileName, byte[] content, Long tenantId) {
        if (docId == null || tenantId == null) {
            throw new IllegalArgumentException("docId 与 tenantId 不能为空");
        }
        long start = System.currentTimeMillis();

        // ---------- ① 解析 ----------
        DocumentTextParser.ParseResult parsed = textParser.parse(content, fileName);
        log.info("[vectorize][解析完成 docId={} chars={} type={}]",
                docId, parsed.getCharCount(), parsed.getDetectedType());

        // ---------- ② 分块 ----------
        AiProperties.Chunk chunkConfig = aiProperties.getChunk();
        TextChunker chunker = new TextChunker(
                chunkConfig.getSize(), chunkConfig.getOverlap(), chunkConfig.getMinLength());
        List<TextChunker.Chunk> chunks = chunker.split(parsed.getText());
        if (chunks.isEmpty()) {
            throw new IllegalStateException("文档分块结果为空（可能全文都短于最小块长度 "
                    + chunkConfig.getMinLength() + " 字符）：" + fileName);
        }
        log.info("[vectorize][分块完成 docId={} chunkCount={} size={} overlap={}]",
                docId, chunks.size(), chunkConfig.getSize(), chunkConfig.getOverlap());

        // ---------- ③ 向量化（分批） ----------
        int batchLimit = Math.min(embeddingService.batchLimit(), aiProperties.getEmbedding().getBatchSize());
        if (batchLimit <= 0) {
            batchLimit = embeddingService.batchLimit();
        }
        List<float[]> allVectors = new ArrayList<>(chunks.size());
        long embedStart = System.currentTimeMillis();
        for (int start2 = 0; start2 < chunks.size(); start2 += batchLimit) {
            int end = Math.min(start2 + batchLimit, chunks.size());
            List<String> batchTexts = new ArrayList<>(end - start2);
            for (int i = start2; i < end; i++) {
                batchTexts.add(chunks.get(i).getContent());
            }
            List<float[]> batchVectors = embeddingService.embedBatch(batchTexts);
            if (batchVectors.size() != batchTexts.size()) {
                throw new IllegalStateException("向量化返回条数不符：请求 " + batchTexts.size()
                        + " 条，返回 " + batchVectors.size() + " 条");
            }
            allVectors.addAll(batchVectors);
        }
        long embedElapsed = System.currentTimeMillis() - embedStart;
        int dimension = embeddingService.dimension();
        log.info("[vectorize][向量化完成 docId={} count={} dim={} batches={} elapsed={}ms]",
                docId, allVectors.size(), dimension,
                (chunks.size() + batchLimit - 1) / batchLimit, embedElapsed);

        // 维度校验：必须与 PG 表 vector(N) 一致，否则插入时报错（提前失败，错误信息更清楚）
        for (int i = 0; i < allVectors.size(); i++) {
            if (allVectors.get(i).length != dimension) {
                throw new IllegalStateException("第 " + i + " 个向量维度异常：期望 " + dimension
                        + " 实际 " + allVectors.get(i).length);
            }
        }

        // ---------- ④ 入库 ----------
        List<VectorChunkRepository.ChunkRow> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            TextChunker.Chunk chunk = chunks.get(i);
            rows.add(VectorChunkRepository.ChunkRow.builder()
                    .id(CHUNK_ID_SEQ.incrementAndGet())
                    .docId(docId)
                    .chunkIndex(chunk.getIndex())
                    .content(chunk.getContent())
                    .embedding(allVectors.get(i))
                    .charCount(chunk.getContent().length())
                    // token 估算：中文 1 字 ≈ 1.2 token（保守取值，仅用于展示与预算粗算）
                    .tokenEstimate((int) Math.ceil(chunk.getContent().length() * 1.2))
                    .metadata(buildMetadata(fileName, chunk.getIndex(), chunk.getOffset()))
                    .tenantId(tenantId)
                    .build());
        }
        chunkRepository.replaceChunks(docId, rows, tenantId);

        long totalElapsed = System.currentTimeMillis() - start;
        VectorizeResult result = new VectorizeResult();
        result.setDocId(docId);
        result.setChunkCount(chunks.size());
        result.setCharCount(parsed.getCharCount());
        result.setDetectedType(parsed.getDetectedType());
        result.setEmbeddingModel(embeddingService.modelName());
        result.setEmbeddingDimension(dimension);
        result.setEmbedElapsedMs(embedElapsed);
        result.setTotalElapsedMs(totalElapsed);
        log.info("[vectorize][完成 docId={} chunks={} total={}ms embed={}ms model={}]",
                docId, chunks.size(), totalElapsed, embedElapsed, embeddingService.modelName());
        return result;
    }

    /**
     * 构建 chunk 的元数据 JSON（文档名、序号、原文偏移）
     *
     * <p>为什么存这些：展示引用时要显示「来自《XX文档》第 N 段」，
     * 点击跳转要用 offset 定位到原文。</p>
     */
    private String buildMetadata(String fileName, int chunkIndex, int offset) {
        // 手工拼 JSON 而非用 Jackson：只 3 个字段且文件名需要转义，
        // 用 Jackson 更安全——这里简单转义引号与反斜杠
        String safeName = fileName == null ? "" : fileName
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
        return String.format("{\"fileName\":\"%s\",\"chunkIndex\":%d,\"offset\":%d}",
                safeName, chunkIndex, offset);
    }

    /**
     * 向量化结果
     */
    @lombok.Data
    public static class VectorizeResult {
        private Long docId;
        private Integer chunkCount;
        private Integer charCount;
        private String detectedType;
        private String embeddingModel;
        private Integer embeddingDimension;
        private Long embedElapsedMs;
        private Long totalElapsedMs;
    }
}
