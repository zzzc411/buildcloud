package com.buildcloud.ai.service.doc.pdf;

import java.util.List;

/**
 * PDF 解析器接口（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么抽象成接口</h3>
 * <p>PDF 是「最没有标准的结构化格式」——同样的文字，可能是：</p>
 * <ul>
 *   <li>文本层（可直接抽取）</li>
 *   <li>矢量图形（文字是路径，抽不出）</li>
 *   <li>扫描图像（需要 OCR）</li>
 *   <li>字体编码损坏（抽出乱码）</li>
 * </ul>
 *
 * <p>没有单一解析器能覆盖全部。所以设计成多实现 + 自动降级链：</p>
 * <pre>
 *   Tika（快，纯文本）
 *     ↓ 乱码/无文本
 *   PDFBox + 表格提取（稍慢，能识别表格）
 *     ↓ 仍失败
 *   OCR（慢，但能处理扫描件与损坏字体）
 * </pre>
 *
 * @author buildcloud
 */
public interface PdfParser {

    /**
     * 解析 PDF
     *
     * @param content  文件字节
     * @param fileName 原始文件名（日志用）
     * @return 解析结果（**即使质量差也返回结果，由调用方按 {@link PdfParseResult#quality()} 决定**）
     * @throws PdfParseException 完全无法解析时抛出
     */
    PdfParseResult parse(byte[] content, String fileName) throws PdfParseException;

    /**
     * 解析器支持的格式标识（text / markdown）
     */
    String format();

    /**
     * 解析器名称
     */
    String name();

    /**
     * PDF 解析异常
     */
    class PdfParseException extends Exception {
        public PdfParseException(String message) {
            super(message);
        }

        public PdfParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 空实现（占位，避免 null） */
    static PdfParseResult empty(String parser) {
        PdfParseResult r = new PdfParseResult();
        r.setParser(parser);
        r.setWarnings(List.of("未返回任何内容"));
        return r;
    }
}
