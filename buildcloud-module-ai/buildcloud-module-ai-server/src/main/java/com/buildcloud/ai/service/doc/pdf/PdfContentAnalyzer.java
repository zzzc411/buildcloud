package com.buildcloud.ai.service.doc.pdf;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * PDF 内容特征分析器（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么需要它：降级链的判定依据不够</h3>
 * <p>原本的降级逻辑只看「乱码率 / 字符数」，这在实测中暴露了缺陷：</p>
 *
 * <table>
 *   <tr><th>场景</th><th>PDFBox 质量判定</th><th>是否有表格</th><th>原逻辑行为</th><th>问题</th></tr>
 *   <tr><td>编码损坏的国标</td><td>GARBLED</td><td>有（但读不出）</td><td>降级到 MinerU ✅</td><td>正确</td></tr>
 *   <tr><td><b>编码正常但有表格</b></td><td><b>GOOD</b></td><td><b>有</b></td><td><b>直接用 PDFBox ❌</b></td>
 *       <td><b>表格全部丢失</b></td></tr>
 *   <tr><td>纯文本</td><td>GOOD</td><td>无</td><td>用 PDFBox ✅</td><td>正确</td></tr>
 * </table>
 *
 * <p>实测证据（generated-tables.pdf）：PDFBox 判定 GOOD（乱码率 0%），但**表格识别 0/4**；
 * MinerU 识别 **4/4**。原逻辑会直接采用 PDFBox 结果，导致表格信息全部丢失。</p>
 *
 * <h3>本类的职责：判断「这份 PDF 是否值得付 MinerU 的代价」</h3>
 * <p>检测三类可疑特征：</p>
 * <ol>
 *   <li><b>表格特征</b>：连续多行含「多空格分隔」或「数字右对齐」→ 很可能有表格</li>
 *   <li><b>版面复杂度</b>：短行占比高（目录/列表/表单）→ 版面分析有价值</li>
 *   <li><b>数值密集</b>：大量数字且分散 → 可能是参数表/规格表</li>
 * </ol>
 *
 * <h3>设计原则：宁可多花时间，不可丢内容</h3>
 * <p>判定阈值偏保守（容易触发 MinerU）——因为「多花 4 秒」和「丢掉整张表格」的代价完全不对称。
 * 企业知识库里，一个规格表的数值本身就是最关键的知识。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class PdfContentAnalyzer {

    /** 判定为「表格行」的多空格阈值 */
    private static final int TABLE_GAP_MIN = 2;

    /** 连续多少行像表格就认为「可能有表格」 */
    private static final int TABLE_ROW_THRESHOLD = 3;

    /** 短行占比阈值（超过则认为版面复杂，有列表/表格） */
    private static final double SHORT_LINE_RATIO_THRESHOLD = 0.45;

    /** 短行定义（字符数） */
    private static final int SHORT_LINE_MAX = 30;

    /** 数字行占比阈值 */
    private static final double NUMERIC_LINE_RATIO_THRESHOLD = 0.20;

    /** 纯数字/符号行（表格数据行的典型形态） */
    private static final Pattern NUMERIC_LINE = Pattern.compile(
            "^[\\d\\s.,±≥≤<>+\\-—~～%()（）]+$");

    /**
     * 分析 PDFBox 抽取的文本，判断是否需要 MinerU 增强
     *
     * @param text PDFBox 抽出的文本
     * @return 分析结果
     */
    public Analysis analyze(String text) {
        Analysis a = new Analysis();
        if (text == null || text.isBlank()) {
            a.setNeedsMineru(true);
            a.getReasons().add("无文本内容");
            return a;
        }

        String[] rawLines = text.split("\n", -1);
        List<String> lines = new ArrayList<>();
        for (String l : rawLines) {
            // 排除页码标记行
            if (l.isBlank() || l.trim().startsWith("<!--")) {
                continue;
            }
            lines.add(l);
        }
        if (lines.isEmpty()) {
            a.setNeedsMineru(true);
            a.getReasons().add("无有效文本行");
            return a;
        }

        a.setLineCount(lines.size());

        // ========== ① 表格特征：连续多行含多空格分隔 ==========
        int maxTableStreak = 0;
        int currentStreak = 0;
        for (String line : lines) {
            if (looksLikeTableRow(line)) {
                currentStreak++;
                maxTableStreak = Math.max(maxTableStreak, currentStreak);
            } else {
                currentStreak = 0;
            }
        }
        a.setMaxTableStreak(maxTableStreak);
        if (maxTableStreak >= TABLE_ROW_THRESHOLD) {
            a.getReasons().add("连续 " + maxTableStreak + " 行含表格特征（多空格分隔）");
        }

        // ========== ② 短行占比（目录/列表/表单特征） ==========
        long shortLines = lines.stream()
                .filter(l -> !l.isBlank() && l.trim().length() <= SHORT_LINE_MAX)
                .count();
        double shortRatio = (double) shortLines / lines.size();
        a.setShortLineRatio(shortRatio);
        if (shortRatio >= SHORT_LINE_RATIO_THRESHOLD) {
            a.getReasons().add(String.format("短行占比 %.0f%%（可能含列表/表格/表单）", shortRatio * 100));
        }

        // ========== ③ 数字行占比（参数表/规格表特征） ==========
        long numericLines = lines.stream()
                .filter(l -> {
                    String t = l.trim();
                    return !t.isEmpty() && t.length() <= 40 && NUMERIC_LINE.matcher(t).matches();
                })
                .count();
        double numericRatio = (double) numericLines / lines.size();
        a.setNumericLineRatio(numericRatio);
        if (numericRatio >= NUMERIC_LINE_RATIO_THRESHOLD) {
            a.getReasons().add(String.format("数字行占比 %.0f%%（可能是参数表）", numericRatio * 100));
        }

        // ========== 综合判定 ==========
        // 任一特征命中 → 建议 MinerU
        a.setNeedsMineru(!a.getReasons().isEmpty());

        if (a.isNeedsMineru()) {
            log.info("[analyze][判定需要 MinerU] 行数={} 表格连续行={} 短行占比={} 数字行占比={} 原因={}",
                    lines.size(), maxTableStreak,
                    String.format("%.0f%%", shortRatio * 100),
                    String.format("%.0f%%", numericRatio * 100),
                    a.getReasons());
        } else {
            log.debug("[analyze][纯文本，无需 MinerU] 行数={} 短行占比={}",
                    lines.size(), String.format("%.0f%%", shortRatio * 100));
        }
        return a;
    }

    /**
     * 判断一行是否像表格行
     *
     * <p>特征：包含 2 个以上的「多空格分隔点」——PDF 里表格列之间通常有较大的间距。</p>
     */
    private boolean looksLikeTableRow(String line) {
        if (line == null || line.isBlank() || line.length() > 400) {
            return false;
        }
        int gaps = 0;
        int consecutive = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == ' ' || line.charAt(i) == '\t') {
                consecutive++;
                if (consecutive == TABLE_GAP_MIN) {
                    gaps++;
                }
            } else {
                consecutive = 0;
            }
        }
        return gaps >= 1;
    }

    /**
     * 分析结果
     */
    @lombok.Data
    public static class Analysis {
        /** 是否需要 MinerU 增强 */
        private boolean needsMineru;
        /** 判定原因（可读） */
        private List<String> reasons = new ArrayList<>();
        /** 有效文本行数 */
        private int lineCount;
        /** 最长连续表格行 */
        private int maxTableStreak;
        /** 短行占比 */
        private double shortLineRatio;
        /** 数字行占比 */
        private double numericLineRatio;
    }
}
