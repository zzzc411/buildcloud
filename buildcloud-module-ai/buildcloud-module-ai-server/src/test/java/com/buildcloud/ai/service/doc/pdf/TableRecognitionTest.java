package com.buildcloud.ai.service.doc.pdf;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 表格识别能力验证（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么需要这组测试</h3>
 * <p>之前用真实的 GB50204-2015 测，结果**两个解析器都识别出 0 个表格**。
 * 但那份 PDF 的**字体资源是损坏的**（`font 'C2_4' not found in resources`），
 * 所有文本层解析都读不出内容——**这不能证明解析器的表格识别能力**。</p>
 *
 * <p>所以本测试**自己生成一份编码正确的带表格 PDF**（真正的 PDF 线条表格），
 * 在公平条件下验证：</p>
 * <ol>
 *   <li>PDFBox 的启发式表格识别能到什么程度</li>
 *   <li>MinerU 的版面分析能识别出多少表格</li>
 *   <li>两者在**编码正常的文档**上的真实差异</li>
 * </ol>
 *
 * @author buildcloud
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TableRecognitionTest {

    private static final Path GENERATED_PDF =
            Paths.get("D:/project/buildcloud/data/sample-docs/generated-tables.pdf");

    private final TestPdfGenerator generator = new TestPdfGenerator();
    private final PdfBoxPdfParser pdfBoxParser = new PdfBoxPdfParser();
    private final MinerUPdfParser minerUParser = new MinerUPdfParser();

    private String usedFont;

    @BeforeAll
    public void generatePdf() throws Exception {
        usedFont = generator.generate(GENERATED_PDF);
        System.out.printf("%n[准备] 生成测试 PDF: %s (%.1f KB)，字体: %s%n",
                GENERATED_PDF.getFileName(), Files.size(GENERATED_PDF) / 1024.0, usedFont);
    }

    @Test
    @DisplayName("① 生成 PDF 自检：文件存在、大小合理、可被解析")
    public void testGenerated() throws Exception {
        assertTrue(Files.exists(GENERATED_PDF), "生成的 PDF 应存在");
        long size = Files.size(GENERATED_PDF);
        assertTrue(size > 10_000, "PDF 应有合理大小（内含嵌入字体），实际 " + size + " 字节");

        System.out.println("\n========== 生成 PDF 自检 ==========");
        System.out.println("路径: " + GENERATED_PDF);
        System.out.printf("大小: %.1f KB%n", size / 1024.0);
        System.out.println("嵌入字体: " + usedFont);

        // 用 PDFBox 解析验证文本可读
        byte[] content = Files.readAllBytes(GENERATED_PDF);
        PdfParseResult r = pdfBoxParser.parse(content, "generated-tables.pdf");
        System.out.println("解析结果: " + r.summary());
        System.out.println("质量: " + r.quality());

        assertTrue(r.getCharCount() > 500, "应抽出足够文本，实际 " + r.getCharCount());
        // 关键：编码正确，乱码率应很低
        assertTrue(r.getGarbledRatio() < 0.02,
                "自己生成的 PDF 乱码率应接近 0，实际 " + String.format("%.2f%%", r.getGarbledRatio() * 100));
        // 中文应能正确读出
        assertTrue(r.getContent().contains("材料") || r.getContent().contains("验收"),
                "应能读出中文内容");
    }

    @Test
    @DisplayName("② PDFBox 表格识别：启发式能识别几个真表格")
    public void testPdfBoxTableRecognition() throws Exception {
        byte[] content = Files.readAllBytes(GENERATED_PDF);
        PdfParseResult r = pdfBoxParser.parse(content, "generated-tables.pdf");

        System.out.println("\n========== PDFBox 表格识别 ==========");
        System.out.println("解析: " + r.summary());
        System.out.println("识别表格数: " + r.getTableCount());
        System.out.println("输出格式: " + r.getFormat());

        // 打印识别到的 Markdown 表格
        String c = r.getContent();
        int idx = c.indexOf("| ");
        if (idx >= 0) {
            int end = c.indexOf("\n\n", idx);
            System.out.println("\n---------- 识别到的表格 ----------");
            System.out.println(c.substring(idx, Math.min(end < 0 ? idx + 600 : end, c.length())));
            System.out.println("---------- 结束 ----------\n");
        } else {
            System.out.println("⚠️ 未识别到表格（启发式失败）\n");
        }

        // 文档里设计有 4 个表格，PDFBox 的启发式至少应识别出部分
        System.out.printf("→ 预期 4 个表格，实际识别 %d 个%n", r.getTableCount());
        assertTrue(r.getCharCount() > 0, "应有内容");
    }

    @Test
    @DisplayName("③ MinerU 表格识别：版面分析能识别几个真表格")
    public void testMineruTableRecognition() throws Exception {
        Assumptions.assumeTrue(minerUParser.isAvailable(), "跳过：MinerU 未安装");

        byte[] content = Files.readAllBytes(GENERATED_PDF);

        long start = System.currentTimeMillis();
        PdfParseResult r = minerUParser.parse(content, "generated-tables.pdf");
        long elapsed = System.currentTimeMillis() - start;

        System.out.println("\n========== MinerU 表格识别 ==========");
        System.out.println("解析: " + r.summary());
        System.out.println("识别表格数: " + r.getTableCount());
        System.out.println("是否结构化: " + r.isStructured());
        System.out.println("耗时: " + elapsed + "ms");

        // 打印 MinerU 输出的 Markdown（含表格）
        System.out.println("\n---------- MinerU Markdown 输出 ----------");
        String c = r.getContent();
        System.out.println(c.length() > 2500 ? c.substring(0, 2500) : c);
        System.out.println("---------- 结束 ----------\n");

        // 统计 Markdown 表格行
        long tableRows = c.lines().filter(l -> l.trim().startsWith("|")).count();
        System.out.println("Markdown 表格行总数: " + tableRows);

        assertTrue(r.getCharCount() > 0, "应有内容");
        // MinerU 的核心能力：应该能识别出表格
        if (r.getTableCount() > 0) {
            System.out.printf("✅ MinerU 识别出 %d 个表格%n", r.getTableCount());
        } else {
            System.out.println("⚠️ MinerU 也未识别出表格");
        }
    }

    @Test
    @DisplayName("⑤ <b>修正验证</b>：编码正常但有表格的 PDF，降级链应自动升级到 MinerU")
    public void testDispatcherUpgradesForTables() throws Exception {
        Assumptions.assumeTrue(minerUParser.isAvailable(), "跳过：MinerU 未安装");

        byte[] content = Files.readAllBytes(GENERATED_PDF);
        PdfParseDispatcher dispatcher = new PdfParseDispatcher(
                pdfBoxParser, minerUParser, new PdfContentAnalyzer());

        var outcome = dispatcher.parse(content, "generated-tables.pdf", false);

        System.out.println("\n========== 降级链修正验证 ==========");
        System.out.println("文件名: " + outcome.getFileName());
        System.out.println("解析步骤: " + outcome.getSteps());
        System.out.println("判定原因: " + outcome.getReasons());
        System.out.println("最终解析器: " + outcome.finalParser());
        System.out.println("是否升级到 MinerU: " + outcome.upgraded());
        System.out.println("结果: " + outcome.getResult().summary());
        if (outcome.getAnalysis() != null) {
            System.out.println("内容分析: 行数=" + outcome.getAnalysis().getLineCount()
                    + " 最长表格连续行=" + outcome.getAnalysis().getMaxTableStreak()
                    + " 短行占比=" + String.format("%.0f%%", outcome.getAnalysis().getShortLineRatio() * 100));
        }
        System.out.println("总耗时: " + outcome.getElapsedMs() + "ms");

        // **核心断言**：这份 PDF 编码正常（质量 GOOD）但有 4 个表格，
        // 修正后的降级链必须识别出「内容需要增强」并升级到 MinerU
        assertTrue(outcome.upgraded(),
                "编码正常但有表格的 PDF 应触发 MinerU 升级，实际最终解析器=" + outcome.finalParser());
        assertTrue(outcome.getResult().getTableCount() >= 3,
                "升级后应识别出多个表格，实际 " + outcome.getResult().getTableCount());

        System.out.printf("✅ 修正生效：表格 %d 个（修正前 PDFBox 只识别 0 个）%n",
                outcome.getResult().getTableCount());
    }

    @Test
    @DisplayName("④ 公平对照：编码正常 PDF 上 PDFBox vs MinerU")
    public void testFairComparison() throws Exception {
        Assumptions.assumeTrue(minerUParser.isAvailable(), "跳过：MinerU 未安装");

        byte[] content = Files.readAllBytes(GENERATED_PDF);

        long t0 = System.currentTimeMillis();
        PdfParseResult box = pdfBoxParser.parse(content, "generated-tables.pdf");
        long boxMs = System.currentTimeMillis() - t0;

        long t1 = System.currentTimeMillis();
        PdfParseResult mineru = minerUParser.parse(content, "generated-tables.pdf");
        long mineruMs = System.currentTimeMillis() - t1;

        System.out.println("\n========== 公平对照（编码正常的 PDF）==========");
        System.out.printf("%-10s %10s %10s %10s %10s %10s%n",
                "解析器", "字符数", "表格数", "结构化", "乱码率", "耗时");
        System.out.println("-".repeat(70));
        System.out.printf("%-10s %10d %10d %10s %9.2f%% %8dms%n",
                "PDFBox", box.getCharCount(), box.getTableCount(),
                box.isStructured(), box.getGarbledRatio() * 100, boxMs);
        System.out.printf("%-10s %10d %10d %10s %9.2f%% %8dms%n",
                "MinerU", mineru.getCharCount(), mineru.getTableCount(),
                mineru.isStructured(), mineru.getGarbledRatio() * 100, mineruMs);

        System.out.println("\n---------- 结论 ----------");
        System.out.printf("表格识别: PDFBox %d 个 vs MinerU %d 个%n",
                box.getTableCount(), mineru.getTableCount());
        System.out.printf("乱码率: PDFBox %.2f%% vs MinerU %.2f%%%n",
                box.getGarbledRatio() * 100, mineru.getGarbledRatio() * 100);
        System.out.printf("速度: PDFBox 快 %.1f 倍%n", (double) mineruMs / Math.max(boxMs, 1));

        assertTrue(box.getCharCount() > 0);
        assertTrue(mineru.getCharCount() > 0);
    }
}
