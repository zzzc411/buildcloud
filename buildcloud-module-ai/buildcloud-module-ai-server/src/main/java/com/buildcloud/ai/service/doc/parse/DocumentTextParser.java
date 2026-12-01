package com.buildcloud.ai.service.doc.parse;

import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 文档文本抽取（Apache Tika）
 *
 * <h3>为什么用 Tika</h3>
 * <ul>
 *   <li><b>格式覆盖广</b>：PDF、DOCX、DOC、TXT、MD、HTML、XLSX 一套代码全支持，
 *       不用为每种格式写一个解析分支；</li>
 *   <li><b>自动识别类型</b>：{@code AutoDetectParser} 按文件魔数判断，不依赖扩展名——
 *       用户把 .doc 改成 .docx 上传也能正确解析；</li>
 *   <li><b>已经在基座依赖树里</b>：基座托管了 {@code tika-core}（做文件类型识别），
 *       本项目只额外引 {@code tika-parsers-standard-package}（W7-P1 的 pom 已加）。</li>
 * </ul>
 *
 * <h3>为什么用 SAX 的 BodyContentHandler 而不是 {@code Tika#parseToString}</h3>
 * <p>{@code parseToString} 内部就是 BodyContentHandler，但它默认**无长度限制**，
 * 遇到恶意构造的超大文档会把整个文本读进堆（一个几百 MB 的 PDF 膨胀成几 GB 字符串）。
 * 这里显式设上限 {@code writeLimit}，超限时 Tika 会抛 {@code SAXException}（我们捕获并截断），
 * 这是**内存安全**的防线。</p>
 *
 * <h3>PDF 解析的现实预期</h3>
 * <p>扫描件（图片型 PDF）**抽不出文本**——Tika 只做文本层抽取，不做 OCR。
 * 这类文档会得到空文本，本实现明确抛异常并提示「需要 OCR」，
 * 而不是静默产出一个空知识库（那样用户会以为是模型不好用）。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class DocumentTextParser {

    /**
     * 单文档最大抽取字符数（约 100 万字）
     *
     * <p>为什么设上限：① 内存安全；② 超过这个长度的文档，分块后有几万个 chunk，
     * 向量化成本与检索噪声都会失控。真处理大文档应走「按章节拆成多个知识库文档」的路子。</p>
     */
    private static final int MAX_CHARS = 1_000_000;

    private final Parser parser = new AutoDetectParser();

    private final Tika tika = new Tika();

    /**
     * 从文件字节流抽取纯文本
     *
     * @param content  文件内容
     * @param fileName 原始文件名（仅用于识别类型与日志；类型判断以内容为准）
     * @return 抽取结果（含文本与元数据）
     * @throws DocumentParseException 解析失败或抽取不到文本
     */
    public ParseResult parse(byte[] content, String fileName) {
        if (content == null || content.length == 0) {
            throw new DocumentParseException("文件内容为空：" + fileName);
        }

        Metadata metadata = new Metadata();
        // Tika 3.x 移除了 Metadata.RESOURCE_NAME_KEY 等常量（统一到 TikaCoreProperties），
        // 这里用标准键名字符串，避免绑死具体版本的常量类
        metadata.set("resourceName", fileName == null ? "unknown" : fileName);
        BodyContentHandler handler = new BodyContentHandler(MAX_CHARS);
        ParseContext context = new ParseContext();
        context.set(Parser.class, parser);

        String detectedType;
        try {
            // 用 Tika 识别真实类型（按魔数，不看扩展名）
            detectedType = tika.detect(content, fileName);
        } catch (Exception e) {
            detectedType = "unknown";
        }

        long start = System.currentTimeMillis();
        try (InputStream input = new ByteArrayInputStream(content)) {
            parser.parse(input, handler, metadata, context);
        } catch (SAXException e) {
            // writeLimit 超限时 Tika 抛 WriteLimitReachedException（SAXException 子类）
            // —— 此时已抽取的内容是有效的，取回来并用
            log.warn("[parse][文档超出 {} 字符上限，已截断 fileName={} type={}]",
                    MAX_CHARS, fileName, detectedType);
        } catch (IOException | TikaException e) {
            throw new DocumentParseException("文档解析失败（" + detectedType + "）：" + e.getMessage(), e);
        }

        String text = handler.toString();
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            throw new DocumentParseException(
                    "文档未能抽取到文本（" + detectedType + "）。常见原因："
                            + "① 扫描/图片型 PDF 需要先 OCR；② 文件损坏；③ 加密文档。"
                            + "文件名：" + fileName);
        }

        ParseResult result = new ParseResult();
        result.setText(trimmed);
        result.setDetectedType(detectedType);
        result.setCharCount(trimmed.length());
        // Tika 3.x 把常用的元数据键放在 TikaCoreProperties 里（Metadata.TITLE/AUTHOR 这两个
        // 常量在 3.x 已移除）。这里直接用标准键名字符串，避免依赖具体版本的常量类。
        result.setTitle(metadata.get("dc:title"));
        result.setAuthor(metadata.get("dc:creator"));
        result.setPageCount(parseIntSafe(metadata.get("xmpTPg:NPages")));
        log.info("[parse][完成] fileName={} type={} chars={} pages={} elapsed={}ms",
                fileName, detectedType, trimmed.length(), result.getPageCount(),
                System.currentTimeMillis() - start);
        return result;
    }

    private Integer parseIntSafe(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析结果
     */
    public static class ParseResult {
        private String text;
        private String detectedType;
        private int charCount;
        private String title;
        private String author;
        private Integer pageCount;

        public String getText() {
            return text;
        }

        public void setText(String text) {
            this.text = text;
        }

        public String getDetectedType() {
            return detectedType;
        }

        public void setDetectedType(String detectedType) {
            this.detectedType = detectedType;
        }

        public int getCharCount() {
            return charCount;
        }

        public void setCharCount(int charCount) {
            this.charCount = charCount;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getAuthor() {
            return author;
        }

        public void setAuthor(String author) {
            this.author = author;
        }

        public Integer getPageCount() {
            return pageCount;
        }

        public void setPageCount(Integer pageCount) {
            this.pageCount = pageCount;
        }
    }

    /**
     * 文档解析失败（业务异常，带用户可读的原因）
     */
    public static class DocumentParseException extends RuntimeException {
        public DocumentParseException(String message) {
            super(message);
        }

        public DocumentParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
