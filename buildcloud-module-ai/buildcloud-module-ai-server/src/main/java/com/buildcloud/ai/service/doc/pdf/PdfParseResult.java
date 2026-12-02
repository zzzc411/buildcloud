package com.buildcloud.ai.service.doc.pdf;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * PDF 解析结果模型（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么要有这个中间模型</h3>
 * <p>PDF 解析有两个层次的产出：</p>
 * <ol>
 *   <li><b>纯文本</b>：Tika/PDFBox 能给的结果（表格被打散、图片丢失）</li>
 *   <li><b>结构化 Markdown</b>：MinerU 能给的（标题层级、表格、公式）</li>
 * </ol>
 *
 * <p>本模型统一表达这两种情形，让上层（分块器、知识库入库）不必关心用哪个解析器。
 * {@link #structured} 字段标记质量等级——上层可据此决定是否信任 chunk 结构。</p>
 *
 * @author buildcloud
 */
@Data
public class PdfParseResult {

    /** 解析器名称（tika / mineru） */
    private String parser;

    /**
     * 输出格式：text | markdown
     *
     * <p>markdown 意味着有标题层级、表格、公式等结构信息；text 则是纯文本流。</p>
     */
    private String format = "text";

    /** 正文内容 */
    private String content = "";

    /** 是否结构化（markdown 且识别到标题） */
    private boolean structured;

    /** 页数（能识别则为实际页数） */
    private Integer pageCount;

    /** 字符数 */
    private int charCount;

    /**
     * 表格数量（识别到的）
     *
     * <p>这是**评估 PDF 解析能力的关键指标**：规范类文档大量内容是表格，
     * 如果表格识别为 0，说明该解析器无法用于此类文档。</p>
     */
    private int tableCount;

    /** 图片数量（提取到的） */
    private int imageCount;

    /**
     * 乱码率（0~1）
     *
     * <p>计算方式：不可打印字符 / 总字符。中文 PDF 常见「字体 ToUnicode 映射缺失」导致的乱码，
     * 这个指标用来判断是否需要用 OCR 模式重试。</p>
     */
    private double garbledRatio;

    /** 解析耗时（毫秒） */
    private long elapsedMs;

    /** 告警/错误信息（解析成功但有瑕疵时记录） */
    private List<String> warnings = new ArrayList<>();

    /**
     * 内容质量判定（综合判断这份 PDF 是否"解析成功"）
     *
     * <p>判定标准（都是经验值，用于自动化决策）：</p>
     * <ul>
     *   <li>字符数 &lt; 100 → 失败（可能是扫描件）</li>
     *   <li>乱码率 &gt; 5% → 质量堪忧（需要用 OCR 重试）</li>
     *   <li>页均字符数 &lt; 20 → 可疑（可能大片空白）</li>
     * </ul>
     */
    public Quality quality() {
        if (charCount < 100) {
            return Quality.FAILED;
        }
        if (garbledRatio > 0.05) {
            return Quality.GARBLED;
        }
        if (pageCount != null && pageCount > 0 && charCount / pageCount < 20) {
            return Quality.SPARSE;
        }
        return Quality.GOOD;
    }

    /**
     * 简要描述（日志与报告用）
     */
    public String summary() {
        return String.format("%s/%s: %d 字, %s 页, %d 表格, %d 图片, 乱码率 %.2f%%, %dms",
                parser, format, charCount, pageCount == null ? "?" : pageCount,
                tableCount, imageCount, garbledRatio * 100, elapsedMs);
    }

    /**
     * 质量等级
     */
    public enum Quality {
        /** 质量良好 */
        GOOD,
        /** 解析成功但内容稀疏（可能大片空白/目录页） */
        SPARSE,
        /** 乱码严重（字体编码损坏，需 OCR） */
        GARBLED,
        /** 解析失败（无文本，可能是扫描件） */
        FAILED
    }
}
