package com.buildcloud.ai.service.doc.parse;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 【对照实验】Tika 解析真实 PDF 的能力边界（W8 文档预处理评估）
 *
 * <h3>这个测试干什么</h3>
 * <p>用**真实的国家标准 PDF**（GB50204-2015 混凝土结构工程施工质量验收规范）跑一遍现有 Tika 解析，
 * 把输出打印出来，用于和 MinerU 做**可视化对比**。</p>
 *
 * <h3>为什么需要这个对照</h3>
 * <p>W7 的知识库全是**纯文本**（代码里的字符串常量），所以「Tika 处理 PDF 行不行」这个问题
 * 从来没被真实检验过。真实企业知识库大量是 PDF 带表格，如果解析质量不行，整个 RAG 的上限就被锁死了。</p>
 *
 * <h3>预期会暴露的问题（写在这里，等测试输出验证）</h3>
 * <ul>
 *   <li><b>表格被打散</b>：规范里大量验收表格，Tika 会输出成「项目 允许偏差 检验方法 数量」这类流水字符；</li>
 *   <li><b>页眉页脚混入</b>：「中华人民共和国国家标准」「第 X 页」会进入正文；</li>
 *   <li><b>多栏/表格列序错乱</b>：单元格内容顺序可能与视觉顺序不一致；</li>
 *   <li><b>公式与符号丢失</b>：±、≥、≤ 等符号可能变形。</li>
 * </ul>
 *
 * @author buildcloud
 */
public class TikaPdfBaselineTest {

    /** 真实样本 PDF 路径（未入库，放 data/sample-docs，已 gitignore） */
    private static final Path SAMPLE_PDF = Paths.get("D:/project/buildcloud/data/sample-docs/GB50204-2015.pdf");

    private final DocumentTextParser parser = new DocumentTextParser();

    @Test
    @DisplayName("【对照】Tika 解析真实国标 PDF：输出结构观察")
    public void testTikaParseRealPdf() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF),
                "跳过：样本 PDF 不存在（" + SAMPLE_PDF + "）");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        System.out.printf("%n========== Tika 解析真实 PDF ==========%n");
        System.out.printf("文件: %s%n", SAMPLE_PDF.getFileName());
        System.out.printf("大小: %.2f MB%n", content.length / 1024.0 / 1024.0);

        long start = System.currentTimeMillis();
        DocumentTextParser.ParseResult result = parser.parse(content, "GB50204-2015.pdf");
        long elapsed = System.currentTimeMillis() - start;

        System.out.printf("解析耗时: %d ms%n", elapsed);
        System.out.printf("识别类型: %s%n", result.getDetectedType());
        System.out.printf("抽取字符数: %d%n", result.getCharCount());
        System.out.printf("页数(元数据): %s%n", result.getPageCount());

        // 打印前 3000 字，直观看表格是否被打散
        String text = result.getText();
        String sample = text.length() > 3000 ? text.substring(0, 3000) : text;
        System.out.println("\n---------- 前 3000 字（观察表格结构）----------");
        System.out.println(sample);
        System.out.println("---------- 输出结束 ----------\n");

        // 结构分析：统计可量化的指标
        System.out.println("\n---------- 结构量化分析 ----------");
        int lines = text.split("\n").length;
        long tableLikeLines = text.lines()
                .filter(l -> l.matches(".*\\s{3,}.*"))   // 连续多空格 = 疑似表格列分隔
                .count();
        long pageHeaderLines = text.lines()
                .filter(l -> l.contains("中华人民共和国国家标准") || l.matches(".*第\\s*\\d+\\s*页.*"))
                .count();
        long numericOnlyLines = text.lines()
                .filter(l -> l.trim().matches("^[\\d\\s.±≥≤<>]+$"))
                .count();

        System.out.printf("总行数: %d%n", lines);
        System.out.printf("疑似表格行（含连续空格）: %d（这些本该是结构化表格）%n", tableLikeLines);
        System.out.printf("页眉页脚行（噪声）: %d%n", pageHeaderLines);
        System.out.printf("纯数字/符号行: %d（单元格碎片）%n", numericOnlyLines);
        System.out.printf("平均行长: %.1f 字%n", (double) text.length() / Math.max(lines, 1));

        assertTrue(result.getCharCount() > 0, "应抽出文本");
        assertTrue(elapsed < 60_000, "解析应在 60 秒内完成");
    }

    @Test
    @DisplayName("【对照】Tika 对表格区域的解析细节：连续 200 行观察")
    public void testTikaTableRegion() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        DocumentTextParser.ParseResult result = parser.parse(content, "GB50204-2015.pdf");
        String text = result.getText();

        List<String> lines = text.lines().toList();
        // 找含"允许偏差"的行（规范表格的典型表头），打印其前后 30 行
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("允许偏差")) {
                idx = i;
                break;
            }
        }
        System.out.println("\n========== 表格区域样本（Tika 输出）==========");
        if (idx >= 0) {
            int from = Math.max(0, idx - 5);
            int to = Math.min(lines.size(), idx + 35);
            for (int i = from; i < to; i++) {
                System.out.printf("%4d | %s%n", i, lines.get(i));
            }
        } else {
            System.out.println("未找到「允许偏差」表头，打印前 50 行代替：");
            for (int i = 0; i < Math.min(50, lines.size()); i++) {
                System.out.printf("%4d | %s%n", i, lines.get(i));
            }
        }
        System.out.println("========== 样本结束 ==========\n");
    }
}
