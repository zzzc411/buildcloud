package com.buildcloud.ai.service.doc.pdf;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Markdown 表格展开器（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么必须展开表格</h3>
 * <p>MinerU 能正确识别表格并输出 Markdown：</p>
 * <pre>
 *   | 材料名称 | 复检批量 | 检验项目 |
 *   | --- | --- | --- |
 *   | 水泥 | 袋装 200 吨 / 散装 500 吨 | 安定性、强度 |
 * </pre>
 *
 * <p><b>但直接把 Markdown 表格塞进 chunk 会有语义问题</b>：</p>
 * <ol>
 *   <li><b>向量化质量差</b>：表头和数据混在一起，embedding 分不清「材料名称」是列名还是数据；
 *       检索「水泥复检批量是多少」时，相似度会很弱；</li>
 *   <li><b>被分块器切断</b>：100 字的分块边界很可能从表格中间切开，导致半张表失去表头；</li>
 *   <li><b>LLM 读错行</b>：长表格中模型容易把相邻行的数值张冠李戴。</li>
 * </ol>
 *
 * <h3>展开方案：每行变成「带主语的完整句子」</h3>
 * <pre>
 *   原文：| 水泥 | 袋装 200 吨 | 安定性、强度 |
 *   展开：水泥的复检批量为 袋装 200 吨，检验项目为 安定性、强度。（表：材料复检批量规定）
 * </pre>
 *
 * <p><b>为什么这样更好</b>：</p>
 * <ul>
 *   <li>每行是**独立可检索的语义单元**——问「水泥复检批量」能精准命中；</li>
 *   <li>保留表名作为上下文，不会「不知道这张表在说什么」；</li>
 *   <li>分块器可以安全切断（每行自成一句）；</li>
 *   <li>LLM 读起来没有歧义。</li>
 * </ul>
 *
 * <h3>什么情况下不展开</h3>
 * <p>极小的表格（≤2 行 × ≤2 列）展开后信息量反而更少，且原 Markdown 已经足够清晰，
 * 此时保留原样。这个阈值可配置。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class MarkdownTableFlattener {

    /** 展开后每行的最大长度（超长则截断数值列） */
    private static final int MAX_SENTENCE_LENGTH = 400;

    /** 不展开的最小规模（行数 × 列数 小于该值则保留原 Markdown） */
    private static final int NO_FLATTEN_THRESHOLD = 4;

    /**
     * 展开 Markdown 里的所有表格
     *
     * @param markdown 原始 Markdown（可能含多个表格）
     * @return 展开结果
     */
    public FlattenResult flatten(String markdown) {
        FlattenResult result = new FlattenResult();
        if (markdown == null || markdown.isBlank()) {
            result.setContent(markdown == null ? "" : markdown);
            return result;
        }

        String[] lines = markdown.split("\n", -1);
        List<String> output = new ArrayList<>(lines.length);
        int tableCount = 0;
        int flattenedRows = 0;
        int i = 0;

        while (i < lines.length) {
            if (!isTableRow(lines[i])) {
                output.add(lines[i]);
                i++;
                continue;
            }

            // ---------- 收集连续表格行 ----------
            List<String> tableRows = new ArrayList<>();
            int j = i;
            while (j < lines.length && isTableRow(lines[j])) {
                tableRows.add(lines[j]);
                j++;
            }

            // 需要至少 2 行（表头 + 分隔行）
            if (tableRows.size() < 2) {
                output.addAll(tableRows);
                i = j;
                continue;
            }

            // 解析表头与数据
            List<List<String>> parsed = new ArrayList<>();
            for (String row : tableRows) {
                parsed.add(splitCells(row));
            }
            List<String> header = parsed.get(0);
            // 跳过分隔行（| --- | --- |）
            int dataStart = 1;
            if (parsed.size() > 1 && isSeparatorRow(tableRows.get(1))) {
                dataStart = 2;
            }

            List<List<String>> dataRows = new ArrayList<>();
            for (int k = dataStart; k < parsed.size(); k++) {
                dataRows.add(parsed.get(k));
            }

            // 找表名（表格前面最近的非空非表格行）
            String caption = findCaption(output);

            // ---------- 判定是否展开 ----------
            int cells = header.size() * Math.max(dataRows.size(), 1);
            if (cells < NO_FLATTEN_THRESHOLD || dataRows.isEmpty()) {
                // 太小，保留原 Markdown
                output.addAll(tableRows);
            } else {
                // 展开成语义句子
                output.add("");
                if (caption != null && !caption.isBlank()) {
                    output.add("【表：" + caption.trim() + "】");
                }
                for (List<String> row : dataRows) {
                    String sentence = buildSentence(header, row);
                    if (!sentence.isBlank()) {
                        output.add(sentence);
                        flattenedRows++;
                    }
                }
                output.add("");
                tableCount++;
            }
            i = j;
        }

        result.setContent(String.join("\n", output));
        result.setTableCount(tableCount);
        result.setFlattenedRows(flattenedRows);
        log.debug("[flatten][表格展开] 表格 {} 个，展开 {} 行", tableCount, flattenedRows);
        return result;
    }

    /**
     * 把一行数据拼成「主语 + 各列谓语」的完整句子
     *
     * <p>格式：{@code 主语是 值1，列2名是 值2，列3名是 值3。}</p>
     * <p>第一列通常充当主语（如「材料名称」的值是「水泥」），其余列作为属性。</p>
     */
    private String buildSentence(List<String> header, List<String> row) {
        if (header.isEmpty() || row.isEmpty()) {
            return "";
        }
        // 第一列作为主语
        String subject = cell(row, 0);
        if (subject.isBlank()) {
            // 首列为空 → 退化为「列出所有属性」
            subject = "该项目";
        }

        StringBuilder sb = new StringBuilder(subject);
        Map<String, String> attrs = new LinkedHashMap<>();
        for (int c = 1; c < header.size(); c++) {
            String key = cell(header, c);
            String value = cell(row, c);
            if (key.isBlank() || value.isBlank()) {
                continue;
            }
            attrs.put(key, value);
        }
        // 首列的表头名也带上（若首列表头有意义）
        String subjectKey = cell(header, 0);
        if (!subjectKey.isBlank() && !"项目".equals(subjectKey)) {
            sb.append("（").append(subjectKey).append("）");
        }

        if (attrs.isEmpty()) {
            // 单列表格：直接陈述
            return sb.append("。").toString();
        }

        sb.append("：");
        boolean first = true;
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            if (!first) {
                sb.append("；");
            }
            first = false;
            sb.append(e.getKey()).append("为").append(e.getValue());
        }
        sb.append("。");

        String sentence = sb.toString();
        return sentence.length() > MAX_SENTENCE_LENGTH
                ? sentence.substring(0, MAX_SENTENCE_LENGTH) + "…"
                : sentence;
    }

    /** 找表格上方最近的非空、非表格行作为表名 */
    private String findCaption(List<String> output) {
        for (int k = output.size() - 1; k >= 0; k--) {
            String line = output.get(k).trim();
            if (line.isEmpty()) {
                continue;
            }
            if (isTableRow(line)) {
                continue;
            }
            // 去掉 Markdown 标题符号
            return line.replaceAll("^#{1,6}\\s*", "");
        }
        return null;
    }

    /** 是否是表格行 */
    private boolean isTableRow(String line) {
        return line != null && line.trim().startsWith("|");
    }

    /** 是否是分隔行（|---|:---:|---|） */
    private boolean isSeparatorRow(String line) {
        return line != null && line.trim().matches("^\\|[\\s:|-]+\\|?$");
    }

    /** 按 | 切分单元格 */
    private List<String> splitCells(String row) {
        List<String> cells = new ArrayList<>();
        String trimmed = row.trim();
        if (trimmed.startsWith("|")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.endsWith("|")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        for (String c : trimmed.split("\\|")) {
            cells.add(c.trim());
        }
        return cells;
    }

    private String cell(List<String> cells, int index) {
        return index < cells.size() ? cells.get(index) : "";
    }

    /**
     * 展开结果
     */
    @lombok.Data
    public static class FlattenResult {
        /** 展开后的内容 */
        private String content;
        /** 展开的表格数 */
        private int tableCount;
        /** 展开的语义句子数 */
        private int flattenedRows;
    }
}
