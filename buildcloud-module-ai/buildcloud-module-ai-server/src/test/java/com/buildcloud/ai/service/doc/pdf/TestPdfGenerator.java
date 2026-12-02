package com.buildcloud.ai.service.doc.pdf;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 生成带表格的测试 PDF（W8，plan-sp-rag-optimization P9 验证）
 *
 * <h3>为什么要自己生成</h3>
 * <p>实测的 GB50204-2015 是**字体资源损坏**的文件，所有文本层解析器都读不出内容，
 * 无法用来验证 MinerU 的真实表格识别能力。</p>
 *
 * <p>本类用 **PDFBox 直接绘制**生成 PDF，保证：</p>
 * <ul>
 *   <li><b>字体编码正确</b>（用嵌入的 TrueType 字体，带 ToUnicode 映射）→ 文本可抽</li>
 *   <li><b>表格用线条绘制</b>（真正的 PDF 表格，不是文字拼的）→ 可被视觉模型识别</li>
 *   <li><b>结构清晰</b>（标题 + 段落 + 多个表格）→ 可验证版面分析</li>
 * </ul>
 *
 * <h3>中文支持</h3>
 * <p>PDFBox 内置的 14 种标准字体**不含中文**。必须加载系统字体（如 Windows 的
 * `C:/Windows/Fonts/msyh.ttc` 或 `simsun.ttc`）并**嵌入**，同时 PDFBox 会自动生成
 * ToUnicode 映射表——这正是损坏 PDF 缺失的东西。</p>
 *
 * @author buildcloud
 */
public class TestPdfGenerator {

    /**
     * 中文字体候选（Windows 系统字体）
     *
     * <p><b>必须用 .ttf 而不是 .ttc</b>（W8 实测踩到）：</p>
     * <ul>
     *   <li>{@code .ttc} 是 TrueType <b>Collection</b>（一个文件含多个字体），
     *       {@code PDType0Font.load(doc, file)} 会报 {@code 'head' table is mandatory}
     *       ——因为它按单字体格式解析，找不到 head 表；</li>
     *   <li>加载 .ttc 需要用 {@code TrueTypeCollection} 按索引取子字体，复杂且易错；</li>
     *   <li>{@code .ttf} 是单字体文件，直接可加载。</li>
     * </ul>
     * <p>所以候选优先放 .ttf（simhei/Deng 都是单字体）。</p>
     */
    private static final String[] CJK_FONT_CANDIDATES = {
            "C:/Windows/Fonts/simhei.ttf",   // 黑体（单字体，9.3MB）
            "C:/Windows/Fonts/Deng.ttf",     // 等线（单字体）
            "C:/Windows/Fonts/SIMLI.TTF",    // 隶书
            "C:/Windows/Fonts/STSONG.TTF",   // 华文宋体
            "C:/Windows/Fonts/msyh.ttc",     // 微软雅黑（ttc，仅作最后手段）
    };

    /** 页面尺寸（A4） */
    private static final float PAGE_W = 595f;
    private static final float PAGE_H = 842f;

    /** 页边距 */
    private static final float MARGIN = 50f;

    /** 字号 */
    private static final float FONT_TITLE = 18f;
    private static final float FONT_HEADING = 13f;
    private static final float FONT_BODY = 10f;
    private static final float FONT_TABLE = 9f;

    /** 行高 */
    private static final float LINE_HEIGHT = 16f;

    /**
     * 生成测试 PDF
     *
     * @param output 输出路径
     * @return 实际使用的字体路径（记录用）
     * @throws IOException 生成失败
     */
    public String generate(Path output) throws IOException {
        String fontPath = findCjkFont();
        if (fontPath == null) {
            throw new IOException("找不到中文字体，候选：" + String.join(", ", CJK_FONT_CANDIDATES));
        }

        try (PDDocument doc = new PDDocument()) {
            // 嵌入字体（关键：这会生成 ToUnicode 映射，使文本可抽取）
            PDFont font = PDType0Font.load(doc, new java.io.File(fontPath));
            PDFont latinFont = new PDType1Font(Standard14Fonts.FontName.HELVETICA);

            PdfCanvas canvas = new PdfCanvas(doc, font, latinFont);
            canvas.newPage();

            // ========== 第 1 页：标题 + 说明 ==========
            canvas.title("筑云项目材料验收规范");
            canvas.body("本标准规定了建筑工程材料进场验收的要求、检验方法和验收标准。");
            canvas.body("本标准适用于本项目所有单位工程的常用材料验收。");
            canvas.blank();

            canvas.heading("1 材料进场验收要求");
            canvas.body("1.1 材料进场必须核验产品合格证、出厂检验报告和第三方检测报告，");
            canvas.body("    并由监理工程师现场抽检确认。未经检验合格的材料不得用于工程实体。");
            canvas.body("1.2 验收记录应归档保存不少于五年。");
            canvas.blank();

            canvas.heading("2 材料复检批量规定");
            canvas.body("各类材料的复检批量应符合表 2-1 的规定。");
            canvas.blank();

            // ========== 表 2-1：材料复检批量（3 列表格） ==========
            canvas.tableCaption("表 2-1 材料复检批量规定");
            canvas.table(
                    new String[]{"材料名称", "复检批量", "检验项目"},
                    new String[][]{
                            {"水泥", "袋装 200 吨 / 散装 500 吨", "安定性、强度"},
                            {"钢筋", "60 吨", "屈服强度、抗拉强度"},
                            {"防水卷材", "1000 卷", "拉力、不透水性"},
                            {"建筑外窗", "100 樘", "气密性、水密性"},
                    });
            canvas.blank();

            // ========== 第 2 页：混凝土养护 ==========
            canvas.newPage();
            canvas.heading("3 混凝土养护规定");
            canvas.body("3.1 混凝土浇筑完成后应在 12 小时内开始养护。");
            canvas.body("3.2 养护时间应符合表 3-1 的规定。");
            canvas.blank();

            // ========== 表 3-1：养护时间（2 列表格） ==========
            canvas.tableCaption("表 3-1 混凝土养护时间");
            canvas.table(
                    new String[]{"水泥类型 / 条件", "养护时间"},
                    new String[][]{
                            {"硅酸盐水泥、普通硅酸盐水泥", "不少于 7 天"},
                            {"掺缓凝型外加剂", "不少于 14 天"},
                            {"有抗渗要求", "不少于 14 天"},
                            {"后浇带混凝土", "不少于 14 天"},
                    });
            canvas.blank();

            canvas.heading("4 混凝土试块留置");
            canvas.body("标准养护 28 天后进行强度检测。试块留置数量应符合表 4-1 的规定。");
            canvas.blank();

            // ========== 表 4-1：试块留置（4 列，含数值） ==========
            canvas.tableCaption("表 4-1 混凝土试块留置数量");
            canvas.table(
                    new String[]{"浇筑量条件", "取样次数", "试件组数", "检测龄期"},
                    new String[][]{
                            {"每 100 盘且不超过 100m³", "不少于 1 次", "1 组", "28 天"},
                            {"每工作班不足 100 盘", "不少于 1 次", "1 组", "28 天"},
                            {"连续浇筑超 1000m³", "每 200m³ 1 次", "1 组", "28 天"},
                            {"每一楼层同配合比", "不少于 1 次", "1 组", "28 天"},
                    });
            canvas.blank();

            canvas.heading("5 允许偏差控制");
            canvas.body("混凝土结构预埋件的允许偏差应符合表 5-1。");
            canvas.blank();

            canvas.tableCaption("表 5-1 预埋件允许偏差");
            canvas.table(
                    new String[]{"项目", "允许偏差(mm)", "检验方法"},
                    new String[][]{
                            {"预埋钢板中心线位置", "3", "尺量检查"},
                            {"预埋管中心线位置", "3", "尺量检查"},
                            {"插筋中心线位置", "5", "尺量检查"},
                            {"预埋螺栓中心线位置", "2", "尺量检查"},
                            {"预留洞中心线位置", "10", "尺量检查"},
                    });

            canvas.finish();

            Files.createDirectories(output.getParent());
            try (OutputStream os = Files.newOutputStream(output)) {
                doc.save(os);
            }
        }
        return fontPath;
    }

    /** 找一个可用的中文字体 */
    private String findCjkFont() {
        for (String candidate : CJK_FONT_CANDIDATES) {
            if (Files.exists(java.nio.file.Paths.get(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    // ============================================================ 绘图辅助

    /**
     * 简易 PDF 画布（管理分页、光标位置）
     *
     * <p>为什么不引入 iText/OpenPDF：它们要么 AGPL（商业限制），要么体积大。
     * 本项目只需要画「标题 + 段落 + 表格」三种元素，PDFBox 的低阶 API 完全够用。</p>
     */
    private static class PdfCanvas {
        private final PDDocument doc;
        private final PDFont font;
        private final PDFont latinFont;
        private PDPageContentStream cs;
        private float y;
        private int pageNo = 0;

        PdfCanvas(PDDocument doc, PDFont font, PDFont latinFont) {
            this.doc = doc;
            this.font = font;
            this.latinFont = latinFont;
        }

        void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            PDPage page = new PDPage(new org.apache.pdfbox.pdmodel.common.PDRectangle(PAGE_W, PAGE_H));
            doc.addPage(page);
            cs = new PDPageContentStream(doc, page);
            y = PAGE_H - MARGIN;
            pageNo++;
        }

        /** 确保剩余空间足够，不够则换页 */
        private void ensureSpace(float need) throws IOException {
            if (y - need < MARGIN) {
                newPage();
            }
        }

        void title(String text) throws IOException {
            ensureSpace(FONT_TITLE * 2);
            writeText(text, FONT_TITLE, MARGIN, y);
            y -= FONT_TITLE * 2;
        }

        void heading(String text) throws IOException {
            ensureSpace(FONT_HEADING * 2);
            writeText(text, FONT_HEADING, MARGIN, y);
            y -= FONT_HEADING * 1.8f;
        }

        void body(String text) throws IOException {
            ensureSpace(LINE_HEIGHT);
            writeText(text, FONT_BODY, MARGIN, y);
            y -= LINE_HEIGHT;
        }

        void blank() {
            y -= LINE_HEIGHT * 0.5f;
        }

        void tableCaption(String text) throws IOException {
            ensureSpace(LINE_HEIGHT * 2);
            writeText(text, FONT_TABLE + 1, MARGIN, y);
            y -= LINE_HEIGHT;
        }

        /**
         * 绘制真正的 PDF 表格（带边框线条）
         *
         * <p>关键：用 {@code cs.addRect()} + {@code fillStroke()} 画单元格边框，
         * 这是 PDF 里「真表格」的标准画法。MinerU 的版面分析模型正是靠这些线条检测表格边界。</p>
         */
        void table(String[] header, String[][] rows) throws IOException {
            int cols = header.length;
            float tableW = PAGE_W - MARGIN * 2;
            float colW = tableW / cols;
            float rowH = LINE_HEIGHT;

            // 列宽按内容长度自适应（简单启发式）
            float[] widths = new float[cols];
            float totalWeight = 0;
            for (int c = 0; c < cols; c++) {
                int maxLen = header[c].length();
                for (String[] row : rows) {
                    maxLen = Math.max(maxLen, row[c].length());
                }
                widths[c] = Math.max(60, Math.min(maxLen * FONT_TABLE * 0.55f, tableW / 2));
                totalWeight += widths[c];
            }
            // 归一化到总宽
            for (int c = 0; c < cols; c++) {
                widths[c] = widths[c] / totalWeight * tableW;
            }

            // 表头
            ensureSpace(rowH * 2);
            drawRow(header, widths, rowH, true);
            // 数据行
            for (String[] row : rows) {
                ensureSpace(rowH);
                drawRow(row, widths, rowH, false);
            }
            y -= LINE_HEIGHT * 0.5f;
        }

        private void drawRow(String[] cells, float[] widths, float rowH, boolean isHeader)
                throws IOException {
            float x = MARGIN;
            for (int c = 0; c < cells.length; c++) {
                // 单元格边框
                cs.setLineWidth(0.6f);
                cs.addRect(x, y - rowH, widths[c], rowH);
                cs.stroke();
                // 单元格文字
                String text = cells[c] == null ? "" : cells[c];
                float fontSize = FONT_TABLE;
                // 超宽则缩小字号（简单处理，避免溢出）
                float textW = measure(text, fontSize);
                while (textW > widths[c] - 6 && fontSize > 5) {
                    fontSize -= 0.5f;
                    textW = measure(text, fontSize);
                }
                drawText(text, fontSize, x + 3, y - rowH + (rowH - fontSize) * 0.35f);
                x += widths[c];
            }
            y -= rowH;
        }

        private void writeText(String text, float fontSize, float x, float yPos) throws IOException {
            drawText(text, fontSize, x, yPos - fontSize);
        }

        private void drawText(String text, float fontSize, float x, float yPos) throws IOException {
            if (text == null || text.isEmpty()) {
                return;
            }
            String safe = sanitize(text);
            cs.beginText();
            cs.setFont(font, fontSize);
            cs.newLineAtOffset(x, yPos);
            try {
                cs.showText(safe);
            } catch (IllegalArgumentException e) {
                // 仍未支持的字符 → 逐字过滤，只保留安全 ASCII 与中文
                cs.showText(safe.replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9\\s.,，。:：/()%\\-+=<>]", "?"));
            }
            cs.endText();
        }

        /**
         * 测量文本宽度
         *
         * <p>注意：{@code getStringWidth} 遇到字体缺失的字形（如 SimHei 没有 ³、±）
         * 会抛 {@code IllegalArgumentException: No glyph for U+00B3}（W8 实测踩到）。
         * 所以测量也必须**用同一个字符过滤**，否则测量与绘制的字符集不一致，
         * 会出现"量出来的宽度没超但画出来溢出"的问题。</p>
         */
        private float measure(String text, float fontSize) {
            String safe = sanitize(text);
            if (safe.isEmpty()) {
                return 0;
            }
            try {
                return font.getStringWidth(safe) / 1000f * fontSize;
            } catch (IOException | IllegalArgumentException e) {
                // 兜底估算：中文 1 字 ≈ 1 个 fontSize，英文 ≈ 0.6
                return safe.length() * fontSize * 0.8f;
            }
        }

        /**
         * 字符过滤：把字体不支持的字符替换为安全等价物
         *
         * <p>SimHei 等中文字体不含部分符号（³ ± ≤ ≥ 等）。直接绘制会抛异常，
         * 所以统一映射为 ASCII 等价写法，保证内容语义不丢且不崩。</p>
         */
        private String sanitize(String text) {
            if (text == null) {
                return "";
            }
            return text
                    .replace("³", "3")     // m³ → m3
                    .replace("²", "2")
                    .replace("≤", "<=")
                    .replace("≥", ">=")
                    .replace("±", "+/-")
                    .replace("℃", "C")
                    .replace("—", "-")
                    .replace("～", "~");
        }

        void finish() throws IOException {
            if (cs != null) {
                cs.close();
            }
        }
    }
}
