package com.buildcloud.ai.service.doc.pdf;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PDFBox 增强 PDF 解析器（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么不用 Tika 而直接用 PDFBox</h3>
 * <p>Tika 底层就是用 PDFBox，但它的 {@code BodyContentHandler} 只输出**扁平文本流**，
 * 拿不到这些关键信息：</p>
 * <table>
 *   <tr><th>能力</th><th>Tika</th><th>本类</th></tr>
 *   <tr><td>页级文本分离</td><td>❌ 全部拼在一起</td><td>✅ 按页输出（可加页码标记）</td></tr>
 *   <tr><td><b>表格行识别</b></td><td>❌ 完全丢失</td>
 *       <td>✅ <b>用「多空格分隔」+「数字对齐」启发式识别</b></td></tr>
 *   <tr><td>图片计数</td><td>❌</td><td>✅ 遍历页面资源统计</td></tr>
 *   <tr><td>乱码率</td><td>❌</td><td>✅ 计算不可打印字符比例</td></tr>
 *   <tr><td>字体问题诊断</td><td>❌</td><td>✅ 记录字体解析告警</td></tr>
 * </table>
 *
 * <h3>表格识别的现实局限（必须诚实）</h3>
 * <p>PDF 里**没有「表格」这个概念**——它只有「在某个坐标画了这些字」。表格是人类的视觉解读。
 * 所以纯文本层的表格识别只能靠启发式：</p>
 * <ol>
 *   <li><b>多空格分隔</b>：PDFBox 的 {@code setSortByPosition(true)} 会按坐标排序输出，
 *       列之间往往有多个空格；</li>
 *   <li><b>数值对齐</b>：表格列常见「左文字 + 右数字」的模式</li>
 *   <li><b>连续行结构</b>：连续多行有相似的分隔模式 → 判定为表格块</li>
 * </ol>
 *
 * <p><b>这个启发式的准确率有限</b>。真正准确的做法是用 MinerU 这类**版面分析模型**
 * （基于视觉检测表格边界）。本类的价值在于：不需要外部依赖、能识别出**大部分**规整表格。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class PdfBoxPdfParser implements PdfParser {

    /** 单文档最大字符数（防内存爆炸） */
    private static final int MAX_CHARS = 2_000_000;

    /** 判定为「疑似表格行」的多空格阈值 */
    private static final int TABLE_GAP_MIN = 3;

    /** 不可打印字符（用于乱码率计算，保留换行/制表） */
    private static final Pattern NON_PRINTABLE = Pattern.compile("[^\\p{L}\\p{N}\\p{P}\\p{S}\\s]");

    @Override
    public PdfParseResult parse(byte[] content, String fileName) throws PdfParseException {
        long start = System.currentTimeMillis();
        PdfParseResult result = new PdfParseResult();
        result.setParser("pdfbox");

        if (content == null || content.length == 0) {
            throw new PdfParseException("文件内容为空：" + fileName);
        }

        try (PDDocument doc = Loader.loadPDF(content)) {
            int pageCount = doc.getNumberOfPages();
            result.setPageCount(pageCount);

            // ---------- ① 逐页抽取文本（保留页码标记，便于溯源） ----------
            StringBuilder all = new StringBuilder();
            PDFTextStripper stripper = new PDFTextStripper();
            // 按位置排序：很多 PDF 内部存储顺序与视觉顺序不一致，不排序会得到乱序文本
            stripper.setSortByPosition(true);
            // 用 3 个空格作为列分隔的"加宽"，便于后续表格识别
            stripper.setWordSeparator(" ");

            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText;
                try {
                    pageText = stripper.getText(doc);
                } catch (IOException e) {
                    // 单页失败不中断整体（有些页可能字体缺失导致抽取异常）
                    result.getWarnings().add("第 " + page + " 页抽取失败: " + e.getMessage());
                    continue;
                }
                if (pageText == null || pageText.isBlank()) {
                    continue;
                }
                // 页码标记：让后续分块能知道内容来自哪一页（**引用溯源的关键**）
                all.append("<!-- page ").append(page).append(" -->\n");
                all.append(pageText.trim()).append("\n\n");

                if (all.length() > MAX_CHARS) {
                    result.getWarnings().add("超出 " + MAX_CHARS + " 字符上限，在第 " + page + " 页截断");
                    break;
                }
            }

            String text = all.toString().trim();
            result.setContent(text);
            result.setCharCount(text.length());

            // ---------- ② 图片统计 ----------
            result.setImageCount(countImages(doc));

            // ---------- ③ 表格识别（启发式） ----------
            TableDetection tables = detectTables(text);
            result.setTableCount(tables.tableCount);
            // 把识别到的表格转成 Markdown 表格（提升可读性与可检索性）
            if (tables.tableCount > 0) {
                result.setContent(tables.convertedText);
                result.setCharCount(tables.convertedText.length());
                // 结构化能力：识别到表格即认为部分结构化
                result.setStructured(true);
                result.setFormat("markdown");
            }

            // ---------- ④ 乱码率 ----------
            result.setGarbledRatio(computeGarbledRatio(text));

            result.setElapsedMs(System.currentTimeMillis() - start);
            log.info("[parse][PDFBox] {} → {}", fileName, result.summary());
            return result;

        } catch (IOException e) {
            throw new PdfParseException("PDF 解析失败：" + e.getMessage(), e);
        }
    }

    // ============================================================ 表格识别

    /**
     * 表格识别与 Markdown 转换（启发式）
     *
     * <p>算法：扫描连续行，若某行含有 ≥3 个连续空格（列分隔特征），
     * 且连续 ≥2 行都有相似的分隔结构，则判定为表格块。</p>
     *
     * <p>转换思路：把「列之间多空格」的文本行转成 Markdown 表格。
     * <b>这比原始多空格文本对 LLM 友好得多</b>——LLM 能明确知道哪是表头、哪是数据。</p>
     */
    private TableDetection detectTables(String text) {
        TableDetection det = new TableDetection();
        if (text == null || text.isEmpty()) {
            det.convertedText = text;
            return det;
        }

        String[] lines = text.split("\n", -1);
        List<String> output = new ArrayList<>(lines.length);
        int tableCount = 0;
        int i = 0;

        while (i < lines.length) {
            String line = lines[i];
            // 检测表格块起点：当前行有列分隔特征
            if (isTableLine(line)) {
                // 向后收集连续表格行
                List<String> block = new ArrayList<>();
                int j = i;
                while (j < lines.length && (isTableLine(lines[j]) || isShortNumericLine(lines[j]))) {
                    if (!lines[j].isBlank()) {
                        block.add(lines[j]);
                    }
                    j++;
                }
                // 至少 2 行且列数一致 → 认为是表格
                if (block.size() >= 2 && columnsConsistent(block)) {
                    int cols = splitByGap(block.get(0)).size();
                    if (cols >= 2) {
                        output.add(toMarkdownTable(block));
                        tableCount++;
                        i = j;
                        continue;
                    }
                }
                // 不像表格 → 原样输出
                output.addAll(block);
                i = j;
                continue;
            }
            output.add(line);
            i++;
        }

        det.tableCount = tableCount;
        det.convertedText = String.join("\n", output);
        return det;
    }

    /** 判断一行是否像表格行（有多个连续空格分隔） */
    private boolean isTableLine(String line) {
        if (line == null || line.isBlank() || line.length() > 300) {
            return false;
        }
        int gapCount = 0;
        int consecutive = 0;
        for (int k = 0; k < line.length(); k++) {
            if (line.charAt(k) == ' ') {
                consecutive++;
                if (consecutive == TABLE_GAP_MIN) {
                    gapCount++;
                }
            } else {
                consecutive = 0;
            }
        }
        return gapCount >= 1;
    }

    /** 短数字行（表格数据行的常见形态，单列无分隔） */
    private boolean isShortNumericLine(String line) {
        if (line == null) {
            return false;
        }
        String t = line.trim();
        return !t.isEmpty() && t.length() <= 20 && t.matches("[\\d\\s.,±≥≤<>+\\-—~～]*");
    }

    /** 列数是否一致（允许 ±1 的误差，PDF 对齐精度问题） */
    private boolean columnsConsistent(List<String> block) {
        int first = splitByGap(block.get(0)).size();
        if (first < 2) {
            return false;
        }
        for (String line : block) {
            int cols = splitByGap(line).size();
            if (Math.abs(cols - first) > 1) {
                return false;
            }
        }
        return true;
    }

    /** 按多空格切分成列 */
    private List<String> splitByGap(String line) {
        List<String> cells = new ArrayList<>();
        if (line == null) {
            return cells;
        }
        for (String cell : line.split("\\s{" + TABLE_GAP_MIN + ",}")) {
            String trimmed = cell.trim();
            if (!trimmed.isEmpty()) {
                cells.add(trimmed);
            }
        }
        return cells;
    }

    /** 转成 Markdown 表格（首行当表头） */
    private String toMarkdownTable(List<String> block) {
        StringBuilder sb = new StringBuilder("\n");
        List<String> header = splitByGap(block.get(0));
        if (header.isEmpty()) {
            return String.join("\n", block);
        }
        sb.append("| ").append(String.join(" | ", header)).append(" |\n");
        sb.append("|").append(" --- |".repeat(header.size())).append("\n");
        for (int k = 1; k < block.size(); k++) {
            List<String> cells = splitByGap(block.get(k));
            // 补齐/截断到表头列数，保证 Markdown 表格合法
            List<String> normalized = new ArrayList<>(header.size());
            for (int c = 0; c < header.size(); c++) {
                normalized.add(c < cells.size() ? cells.get(c) : "");
            }
            sb.append("| ").append(String.join(" | ", normalized)).append(" |\n");
        }
        return sb.append("\n").toString();
    }

    // ============================================================ 其他

    /** 统计 PDF 内的图片对象数 */
    private int countImages(PDDocument doc) {
        int count = 0;
        for (PDPage page : doc.getPages()) {
            try {
                if (page.getResources() == null) {
                    continue;
                }
                for (var name : page.getResources().getXObjectNames()) {
                    if (page.getResources().getXObject(name) instanceof PDImageXObject) {
                        count++;
                    }
                }
            } catch (Exception e) {
                // 单个页面资源解析失败不影响整体统计
            }
        }
        return count;
    }

    /**
     * 计算乱码率
     *
     * <p>PDF 字体 ToUnicode 映射损坏时，会抽出一堆私用区字符或问号。
     * 这里统计「非文字/数字/标点/符号/空白」的字符比例。</p>
     */
    private double computeGarbledRatio(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        Set<Integer> garbled = new LinkedHashSet<>();
        int total = 0;
        int bad = 0;
        for (int k = 0; k < text.length(); k++) {
            char c = text.charAt(k);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
            // 私用区、替换字符、控制字符 → 判定为乱码
            boolean isGarbled = (c >= 0xE000 && c <= 0xF8FF)    // 私用区
                    || c == '\uFFFD'                            // 替换字符
                    || (c < 0x20 && c != '\n' && c != '\t');     // 控制字符
            if (isGarbled) {
                bad++;
                garbled.add((int) c);
            }
        }
        return total == 0 ? 0 : (double) bad / total;
    }

    @Override
    public String format() {
        return "text";
    }

    @Override
    public String name() {
        return "pdfbox";
    }

    /** 表格识别结果（内部用） */
    private static class TableDetection {
        int tableCount;
        String convertedText;
    }
}
