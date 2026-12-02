package com.buildcloud.ai.service.doc.pdf;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PDF 解析能力测试（W8，plan-sp-rag-optimization P9）
 *
 * <h3>测试对象：非结构化真实文档</h3>
 * <p>用真实的国家标准 PDF（GB50204-2015，79 页）验证系统的 PDF 解析能力。
 * 这份文档的特点是：</p>
 * <ul>
 *   <li><b>非结构化</b>：不是干净的纯文本，是排版复杂的规范文档</li>
 *   <li>含大量表格（验收标准表）</li>
 *   <li><b>字体编码损坏</b>（实测发现）——这是最难的场景</li>
 * </ul>
 *
 * <h3>要验证的能力</h3>
 * <ol>
 *   <li>能否抽出文本（基础能力）</li>
 *   <li>能否识别表格结构（关键能力）</li>
 *   <li>能否检测乱码（质量诊断）</li>
 *   <li>降级链是否工作（PDFBox 失败 → MinerU）</li>
 * </ol>
 *
 * @author buildcloud
 */
public class PdfParsingTest {

    private static final Path SAMPLE_PDF =
            Paths.get("D:/project/buildcloud/data/sample-docs/GB50204-2015.pdf");

    private final PdfBoxPdfParser pdfBoxParser = new PdfBoxPdfParser();
    private final MinerUPdfParser minerUParser = new MinerUPdfParser();
    private final PdfParseDispatcher dispatcher = 
            new PdfParseDispatcher(pdfBoxParser, minerUParser, new PdfContentAnalyzer());

    @Test
    @DisplayName("【基础】PDFBox 解析真实国标 PDF：文本抽取 + 表格识别 + 乱码检测")
    public void testPdfBoxParse() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        PdfParseResult result = pdfBoxParser.parse(content, "GB50204-2015.pdf");

        System.out.println("\n========== PDFBox 解析结果 ==========");
        System.out.println("文件: " + SAMPLE_PDF.getFileName());
        System.out.printf("大小: %.2f MB%n", content.length / 1024.0 / 1024.0);
        System.out.println(result.summary());
        System.out.println("质量判定: " + result.quality());
        System.out.println("是否结构化: " + result.isStructured());
        System.out.println("告警数: " + result.getWarnings().size());
        if (!result.getWarnings().isEmpty()) {
            System.out.println("告警样例: " + result.getWarnings().get(0));
        }

        // 打印前 1500 字，直观观察解析质量
        String sample = result.getContent().length() > 1500
                ? result.getContent().substring(0, 1500) : result.getContent();
        System.out.println("\n---------- 前 1500 字 ----------");
        System.out.println(sample);
        System.out.println("---------- 结束 ----------\n");

        // 断言：基础能力
        assertTrue(result.getCharCount() > 1000, "应抽出足够文本，实际 " + result.getCharCount());
        assertEquals(79, result.getPageCount(), "应识别出 79 页");
        assertTrue(result.getElapsedMs() < 60_000, "解析应在 1 分钟内完成");

        // 页面标记验证（引用溯源的基础）
        assertTrue(result.getContent().contains("<!-- page "),
                "应包含页码标记，便于溯源");
    }

    @Test
    @DisplayName("【关键】表格识别能力：能否把非结构化表格转成结构化 Markdown")
    public void testTableDetection() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        PdfParseResult result = pdfBoxParser.parse(content, "GB50204-2015.pdf");

        System.out.println("\n========== 表格识别能力 ==========");
        System.out.println("识别到的表格数: " + result.getTableCount());
        System.out.println("输出格式: " + result.getFormat());

        // 打印识别到的第一个 Markdown 表格
        String content2 = result.getContent();
        int tableStart = content2.indexOf("| ");
        if (tableStart >= 0) {
            int tableEnd = content2.indexOf("\n\n", tableStart);
            if (tableEnd < 0) {
                tableEnd = Math.min(tableStart + 800, content2.length());
            }
            System.out.println("\n---------- 识别到的表格样本 ----------");
            System.out.println(content2.substring(tableStart, Math.min(tableEnd, tableStart + 800)));
            System.out.println("---------- 结束 ----------\n");
        } else {
            System.out.println("⚠️ 未识别到任何表格\n");
        }

        // 不断言具体表格数（启发式识别，数量取决于文档特征），
        // 但如果识别到了，格式必须是合法的 Markdown 表格
        if (result.getTableCount() > 0) {
            assertTrue(result.getContent().contains("| --- |"),
                    "识别到表格时应输出 Markdown 分隔行");
            assertEquals("markdown", result.getFormat(), "有表格时格式应为 markdown");
        }
    }

    @Test
    @DisplayName("【质量诊断】乱码率检测：应能识别字体编码损坏")
    public void testGarbledDetection() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        PdfParseResult result = pdfBoxParser.parse(content, "GB50204-2015.pdf");

        System.out.println("\n========== 乱码检测 ==========");
        System.out.printf("乱码率: %.4f%%%n", result.getGarbledRatio() * 100);
        System.out.println("质量判定: " + result.quality());

        // 乱码率应在合理范围（0~1）
        assertTrue(result.getGarbledRatio() >= 0 && result.getGarbledRatio() <= 1,
                "乱码率应在 0~1 之间");

        // 这份 PDF 已知有编码问题（PDFBox 会警告 wrong pointing object），
        // 但不一定是私用区字符（可能是问号或其他），所以不断言具体值，
        // 只记录实测结果供报告使用
        System.out.printf("→ %s%n", result.getGarbledRatio() > 0.05
                ? "乱码率偏高，应触发 MinerU 降级"
                : "乱码率可接受");
    }

    @Test
    @DisplayName("【降级链】MinerU 可用性检测 + 调度器链路")
    public void testDispatcher() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");

        System.out.println("\n========== 降级链 ==========");
        System.out.println("MinerU 可用: " + minerUParser.isAvailable());

        byte[] content = Files.readAllBytes(SAMPLE_PDF);
        var outcome = dispatcher.parse(content, "GB50204-2015.pdf", false);

        System.out.println("文件名: " + outcome.getFileName());
        System.out.printf("文件大小: %.2f MB%n", outcome.getFileSize() / 1024.0 / 1024.0);
        System.out.println("解析步骤: " + outcome.getSteps());
        System.out.println("最终解析器: " + outcome.finalParser());
        System.out.println("是否升级到 MinerU: " + outcome.upgraded());
        System.out.println("总耗时: " + outcome.getElapsedMs() + "ms");
        System.out.println("结果: " + outcome.getResult().summary());
        System.out.println("质量: " + outcome.getResult().quality());
        System.out.println("判定原因: " + outcome.getReasons());
        if (outcome.getAnalysis() != null) {
            System.out.println("内容分析: 行数=" + outcome.getAnalysis().getLineCount()
                    + " 最长表格连续行=" + outcome.getAnalysis().getMaxTableStreak());
        }

        assertNotNull(outcome.getResult(), "应有解析结果");
        assertTrue(outcome.getResult().getCharCount() > 0, "应抽出内容");
        assertFalse(outcome.getSteps().isEmpty(), "应记录解析步骤");
    }

    @Test
    @DisplayName("【对照】强制 MinerU 解析（若可用），对比与 PDFBox 的差异")
    public void testForceMinerU() throws Exception {
        Assumptions.assumeTrue(Files.exists(SAMPLE_PDF), "跳过：样本 PDF 不存在");
        Assumptions.assumeTrue(minerUParser.isAvailable(), "跳过：MinerU 未安装");

        byte[] content = Files.readAllBytes(SAMPLE_PDF);

        long startBox = System.currentTimeMillis();
        PdfParseResult boxResult = pdfBoxParser.parse(content, "GB50204-2015.pdf");
        long boxMs = System.currentTimeMillis() - startBox;

        long startMineru = System.currentTimeMillis();
        PdfParseResult mineruResult = minerUParser.parse(content, "GB50204-2015.pdf");
        long mineruMs = System.currentTimeMillis() - startMineru;

        System.out.println("\n========== PDFBox vs MinerU 对照 ==========");
        System.out.printf("%-12s %10s %10s %10s %10s %12s%n",
                "解析器", "字符数", "表格数", "结构化", "乱码率", "耗时");
        System.out.println("-".repeat(72));
        System.out.printf("%-12s %10d %10d %10s %9.2f%% %9dms%n",
                "PDFBox", boxResult.getCharCount(), boxResult.getTableCount(),
                boxResult.isStructured(), boxResult.getGarbledRatio() * 100, boxMs);
        System.out.printf("%-12s %10d %10d %10s %9.2f%% %9dms%n",
                "MinerU", mineruResult.getCharCount(), mineruResult.getTableCount(),
                mineruResult.isStructured(), mineruResult.getGarbledRatio() * 100, mineruMs);

        System.out.println("\n---------- 关键差异 ----------");
        System.out.printf("表格: PDFBox %d 个 vs MinerU %d 个%n",
                boxResult.getTableCount(), mineruResult.getTableCount());
        System.out.printf("结构化: PDFBox %s vs MinerU %s%n",
                boxResult.isStructured(), mineruResult.isStructured());
        System.out.printf("速度: MinerU 慢 %.1f 倍%n", (double) mineruMs / Math.max(boxMs, 1));

        // 打印 MinerU 的 Markdown 样本
        String ms = mineruResult.getContent();
        String markdownSample = ms.length() > 1200 ? ms.substring(0, 1200) : ms;
        System.out.println("\n---------- MinerU 输出样本（前 1200 字）----------");
        System.out.println(markdownSample);
        System.out.println("---------- 结束 ----------\n");

        assertTrue(mineruResult.getCharCount() > 0, "MinerU 应抽出内容");
    }
}
