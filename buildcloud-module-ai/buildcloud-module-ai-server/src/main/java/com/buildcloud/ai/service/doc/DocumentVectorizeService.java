package com.buildcloud.ai.service.doc;

import com.buildcloud.ai.dal.vector.VectorChunkRepository;
import com.buildcloud.ai.framework.config.AiProperties;
import com.buildcloud.ai.service.doc.chunk.TextChunker;
import com.buildcloud.ai.service.doc.parse.DocumentTextParser;
import com.buildcloud.ai.service.doc.pdf.MarkdownTableFlattener;
import com.buildcloud.ai.service.doc.pdf.MinerUPdfParser;
import com.buildcloud.ai.service.doc.pdf.PdfBoxPdfParser;
import com.buildcloud.ai.service.doc.pdf.PdfContentAnalyzer;
import com.buildcloud.ai.service.doc.pdf.PdfParseDispatcher;
import com.buildcloud.ai.service.doc.pdf.PdfParseResult;
import com.buildcloud.ai.service.embedding.EmbeddingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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

    /** PDF 解析调度器（W8-P9）：Tika 无法处理 PDF 的表格/版面，需要单独的解析链 */
    private final PdfParseDispatcher pdfDispatcher;
    /** Markdown 表格展开器（W8-P9）：把表格转成可检索的语义句子 */
    private final MarkdownTableFlattener tableFlattener;

    /**
     * 主构造器（Spring 用这个装配）
     *
     * <p>【W8 云端部署实证】本类有 2 个构造器，Spring 无法自动判断该用哪个，
     * 会退化为「寻找无参构造器」→ {@code NoSuchMethodException: <init>()} → 启动失败。</p>
     *
     * <p>报错原文：</p>
     * <pre>
     * BeanInstantiationException: Failed to instantiate [DocumentVectorizeService]:
     * No default constructor found
     * Caused by: java.lang.NoSuchMethodException: DocumentVectorizeService.&lt;init&gt;()
     * </pre>
     *
     * <p>修复：显式标注 {@code @Autowired}，告诉 Spring 用这个。</p>
     */
    @Autowired
    public DocumentVectorizeService(DocumentTextParser textParser,
                                    EmbeddingService embeddingService,
                                    VectorChunkRepository chunkRepository,
                                    AiProperties aiProperties,
                                    PdfParseDispatcher pdfDispatcher,
                                    MarkdownTableFlattener tableFlattener) {
        this.textParser = textParser;
        this.embeddingService = embeddingService;
        this.chunkRepository = chunkRepository;
        this.aiProperties = aiProperties;
        this.pdfDispatcher = pdfDispatcher;
        this.tableFlattener = tableFlattener;
    }

    /**
     * 兼容构造器：不传 PDF 组件（默认自建）
     *
     * <p>为什么保留：6 个已有测试都用 4 参数构造器。如果全改，既增加改动面，
     * 又让「测试与生产装配差异」变大。这里给一个默认实现，测试无需改动。</p>
     *
     * <p>注意：默认构造的 MinerU 解析器仍会做路径探测，找不到 CLI 时自动降级到 PDFBox——
     * 这对单测是安全的（不会因为环境缺少 MinerU 而失败）。</p>
     */
    public DocumentVectorizeService(DocumentTextParser textParser,
                                    EmbeddingService embeddingService,
                                    VectorChunkRepository chunkRepository,
                                    AiProperties aiProperties) {
        this(textParser, embeddingService, chunkRepository, aiProperties,
                new PdfParseDispatcher(new PdfBoxPdfParser(), new MinerUPdfParser(),
                        new PdfContentAnalyzer()),
                new MarkdownTableFlattener());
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
        // 【W8-P9】PDF 走专门链路：Tika 无法处理表格/版面/字体损坏，需要 PDFBox + MinerU 降级
        String text;
        String detectedType;
        boolean fromPdf = isPdf(fileName, content);
        // PDF 专项信息先用局部变量收集，方法末尾统一赋给 result
        // （result 对象在流程后段才创建，这里直接调 setter 会编译不过——W8 实测踩到）
        String pdfParserUsed = null;
        Integer pdfTableCount = null;
        String pdfQuality = null;
        Integer flattenedTableCount = null;
        Integer flattenedRows = null;

        if (fromPdf) {
            try {
                var outcome = pdfDispatcher.parse(content, fileName, false);
                PdfParseResult pdfResult = outcome.getResult();
                text = pdfResult.getContent();
                detectedType = "application/pdf(" + pdfResult.getParser() + ")";
                pdfParserUsed = pdfResult.getParser();
                pdfTableCount = pdfResult.getTableCount();
                pdfQuality = pdfResult.quality().name();

                // 表格展开：把 Markdown 表格转成可检索的语义句子
                if (pdfResult.getTableCount() > 0) {
                    MarkdownTableFlattener.FlattenResult flat = tableFlattener.flatten(text);
                    if (flat.getTableCount() > 0) {
                        text = flat.getContent();
                        flattenedTableCount = flat.getTableCount();
                        flattenedRows = flat.getFlattenedRows();
                        log.info("[vectorize][表格已展开 docId={} 表格={} 句子={}]",
                                docId, flat.getTableCount(), flat.getFlattenedRows());
                    }
                }
                log.info("[vectorize][PDF 解析完成 docId={} parser={} chars={} tables={} quality={}]",
                        docId, pdfResult.getParser(), text.length(),
                        pdfResult.getTableCount(), pdfResult.quality());
            } catch (Exception e) {
                // PDF 解析失败 → 回退到通用文本解析器（可能也失败，但那会给出更通用的错误）
                log.warn("[vectorize][PDF 解析失败，回退通用解析 docId={}]", docId, e);
                DocumentTextParser.ParseResult fallback = textParser.parse(content, fileName);
                text = fallback.getText();
                detectedType = fallback.getDetectedType() + "(fallback)";
            }
        } else {
            DocumentTextParser.ParseResult parsed = textParser.parse(content, fileName);
            text = parsed.getText();
            detectedType = parsed.getDetectedType();
        }
        log.info("[vectorize][解析完成 docId={} chars={} type={}]",
                docId, text.length(), detectedType);

        // ---------- ② 分块 ----------
        AiProperties.Chunk chunkConfig = aiProperties.getChunk();
        TextChunker chunker = new TextChunker(
                chunkConfig.getSize(), chunkConfig.getOverlap(), chunkConfig.getMinLength());
        List<TextChunker.Chunk> chunks = chunker.split(text);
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
        result.setCharCount(text.length());
        result.setDetectedType(detectedType);
        result.setEmbeddingModel(embeddingService.modelName());
        result.setEmbeddingDimension(dimension);
        result.setEmbedElapsedMs(embedElapsed);
        result.setTotalElapsedMs(totalElapsed);
        // PDF 专项信息（非 PDF 时为 null）
        result.setPdfParser(pdfParserUsed);
        result.setPdfTableCount(pdfTableCount);
        result.setPdfQuality(pdfQuality);
        result.setFlattenedTableCount(flattenedTableCount);
        result.setFlattenedRows(flattenedRows);
        log.info("[vectorize][完成 docId={} chunks={} total={}ms embed={}ms model={}]",
                docId, chunks.size(), totalElapsed, embedElapsed, embeddingService.modelName());
        return result;
    }

    /**
     * 判断是否是 PDF
     *
     * <p>双重判断：扩展名 + 魔数（{@code %PDF-}）。
     * 只看扩展名不可靠（用户可能改过名）；只看魔数则要对所有文件读前 5 字节，
     * 对纯文本文件没必要。</p>
     */
    private boolean isPdf(String fileName, byte[] content) {
        if (fileName != null && fileName.toLowerCase().endsWith(".pdf")) {
            return true;
        }
        if (content != null && content.length >= 5) {
            return content[0] == '%' && content[1] == 'P' && content[2] == 'D'
                    && content[3] == 'F' && content[4] == '-';
        }
        return false;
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

        // ---------- PDF 专项（W8-P9）----------
        /** PDF 解析器（pdfbox / mineru；非 PDF 为 null） */
        private String pdfParser;
        /** PDF 识别到的表格数 */
        private Integer pdfTableCount;
        /** PDF 解析质量（GOOD/SPARSE/GARBLED/FAILED） */
        private String pdfQuality;
        /** 展开成语义句子的表格数 */
        private Integer flattenedTableCount;
        /** 展开得到的句子数 */
        private Integer flattenedRows;
    }
}
