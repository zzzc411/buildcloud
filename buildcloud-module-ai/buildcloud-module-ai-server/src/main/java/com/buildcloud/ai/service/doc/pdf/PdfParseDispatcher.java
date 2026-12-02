package com.buildcloud.ai.service.doc.pdf;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * PDF 解析调度器（W8，plan-sp-rag-optimization P9）
 *
 * <h3>核心设计：双条件驱动的自动降级链</h3>
 * <pre>
 *   ① 先用 PDFBox（快，纯文本）
 *        ↓
 *   ② 两条判定线（任一命中 → 升级到 MinerU）：
 *      【质量线】乱码率 > 5% 或 字符数 < 100  → 文本读不准
 *      【内容线】检测到表格特征 / 短行占比高 / 数字密集 → 结构会丢
 *        ↓ 都没命中
 *      ✅ 直接用 PDFBox（省时间）
 *        ↓ 命中
 *   ③ 用 MinerU（慢，版面分析）
 *        ↓ 成功
 *      ✅ 返回 MinerU 结果（表格保留为 Markdown）
 *        ↓ 失败
 *   ④ 回退 PDFBox 结果 + 记录告警
 * </pre>
 *
 * <h3>为什么必须加「内容线」（W8 实测教训）</h3>
 * <p>初版只看质量线，实测暴露严重缺陷：</p>
 * <table>
 *   <tr><th>文档</th><th>PDFBox 质量</th><th>表格识别</th><th>初版行为</th></tr>
 *   <tr><td>编码损坏的国标</td><td>GARBLED</td><td>0</td><td>降级 ✅</td></tr>
 *   <tr><td><b>编码正常但有 4 个表格</b></td><td><b>GOOD</b></td><td><b>0/4</b></td>
 *       <td><b>不降级 ❌ 表格全丢</b></td></tr>
 * </table>
 *
 * <p><b>教训：质量好 ≠ 内容完整。</b>乱码率为 0 只说明「字读对了」，
 * 但 PDF 的表格结构在纯文本抽取中**必然丢失**——这不是质量问题，是**格式特性**。
 * 所以要单独检测「有没有表格」，而不是只检测「文字读得准不准」。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Service
public class PdfParseDispatcher {

    /** 乱码率阈值：超过则降级 */
    private static final double GARBLED_THRESHOLD = 0.05;

    /** 字符数下限：低于则降级（可能是扫描件） */
    private static final int MIN_CHARS = 100;

    private final PdfBoxPdfParser pdfBoxParser;
    private final MinerUPdfParser minerUParser;
    private final PdfContentAnalyzer contentAnalyzer;

    public PdfParseDispatcher(PdfBoxPdfParser pdfBoxParser,
                              MinerUPdfParser minerUParser,
                              PdfContentAnalyzer contentAnalyzer) {
        this.pdfBoxParser = pdfBoxParser;
        this.minerUParser = minerUParser;
        this.contentAnalyzer = contentAnalyzer;
    }

    /**
     * 智能解析 PDF
     *
     * @param content     文件字节
     * @param fileName    文件名
     * @param forceMinerU 强制用 MinerU（对比实验用）
     * @return 调度结果（含降级链记录）
     */
    public ParseOutcome parse(byte[] content, String fileName, boolean forceMinerU)
            throws PdfParser.PdfParseException {
        ParseOutcome outcome = new ParseOutcome();
        outcome.setFileName(fileName);
        outcome.setFileSize(content == null ? 0 : content.length);
        long start = System.currentTimeMillis();

        // ========== ① PDFBox（默认路径） ==========
        PdfParseResult boxResult = null;
        PdfContentAnalyzer.Analysis analysis = null;

        if (!forceMinerU) {
            try {
                boxResult = pdfBoxParser.parse(content, fileName);
                outcome.addStep("pdfbox", boxResult.quality().name(), boxResult.getElapsedMs());
                log.info("[dispatch][PDFBox] {} → 质量={} {}", fileName,
                        boxResult.quality(), boxResult.summary());

                // ---------- 判定线一：质量 ----------
                boolean qualityBad = boxResult.getGarbledRatio() > GARBLED_THRESHOLD
                        || boxResult.getCharCount() < MIN_CHARS;

                if (qualityBad) {
                    outcome.getReasons().add(String.format(
                            "质量不佳：%d 字，乱码率 %.2f%%", boxResult.getCharCount(),
                            boxResult.getGarbledRatio() * 100));
                    log.warn("[dispatch][质量线命中] {} 乱码率={} 字符数={}",
                            fileName, String.format("%.2f%%", boxResult.getGarbledRatio() * 100),
                            boxResult.getCharCount());
                } else {
                    // ---------- 判定线二：内容特征 ----------
                    analysis = contentAnalyzer.analyze(boxResult.getContent());
                    outcome.setAnalysis(analysis);
                    if (analysis.isNeedsMineru()) {
                        outcome.getReasons().addAll(analysis.getReasons());
                        log.info("[dispatch][内容线命中] {} 需要 MinerU 保留结构：{}",
                                fileName, analysis.getReasons());
                    } else {
                        // 两条线都没命中 → 直接用 PDFBox
                        outcome.setResult(boxResult);
                        outcome.getReasons().add("纯文本无表格特征，PDFBox 足够");
                        outcome.setElapsedMs(System.currentTimeMillis() - start);
                        log.info("[dispatch][PDFBox 直接采用] {} {}", fileName, boxResult.summary());
                        return outcome;
                    }
                }
            } catch (Exception e) {
                outcome.addStep("pdfbox", "FAILED", System.currentTimeMillis() - start);
                outcome.getReasons().add("PDFBox 异常：" + e.getMessage());
                log.warn("[dispatch][PDFBox 异常] {}", fileName, e);
            }
        } else {
            outcome.getReasons().add("强制 MinerU 模式");
        }

        // ========== ② MinerU（质量兜底 + 结构增强） ==========
        if (minerUParser.isAvailable()) {
            try {
                PdfParseResult mineruResult = minerUParser.parse(content, fileName);
                outcome.addStep("mineru", mineruResult.quality().name(), mineruResult.getElapsedMs());
                log.info("[dispatch][MinerU] {} → 质量={} {}", fileName,
                        mineruResult.quality(), mineruResult.summary());

                // MinerU 结果比 PDFBox 好（字符更多、表格更多、或 PDFBox 失败）→ 采用
                boolean better = boxResult == null
                        || mineruResult.getTableCount() > boxResult.getTableCount()
                        || mineruResult.getCharCount() > boxResult.getCharCount() * 1.1
                        || mineruResult.getGarbledRatio() < boxResult.getGarbledRatio() / 2;

                if (better) {
                    outcome.setResult(mineruResult);
                    outcome.getReasons().add("MinerU 结果更优（表格 "
                            + mineruResult.getTableCount() + " 个）");
                    outcome.setElapsedMs(System.currentTimeMillis() - start);
                    return outcome;
                }
                outcome.getReasons().add("MinerU 未优于 PDFBox，保留 PDFBox");
            } catch (Exception e) {
                outcome.addStep("mineru", "FAILED", System.currentTimeMillis() - start);
                outcome.getReasons().add("MinerU 失败：" + e.getMessage());
                log.warn("[dispatch][MinerU 失败] {}", fileName, e);
            }
        } else {
            outcome.addStep("mineru", "UNAVAILABLE", 0);
            outcome.getReasons().add("MinerU 未安装，无法增强");
        }

        // ========== ③ 回退 PDFBox ==========
        if (boxResult != null) {
            outcome.setResult(boxResult);
            outcome.getReasons().add("回退 PDFBox 结果（质量=" + boxResult.quality() + "）");
            outcome.setElapsedMs(System.currentTimeMillis() - start);
            return outcome;
        }

        throw new PdfParser.PdfParseException("所有 PDF 解析器均失败：" + fileName
                + "，尝试：" + outcome.getSteps());
    }

    /**
     * 调度结果
     */
    @lombok.Data
    public static class ParseOutcome {
        private String fileName;
        private long fileSize;
        private PdfParseResult result;
        /** 每个解析器的尝试记录 */
        private List<String> steps = new ArrayList<>();
        /** 判定原因（为什么降级/为什么不降级） */
        private List<String> reasons = new ArrayList<>();
        /** 内容分析结果（可能为 null） */
        private PdfContentAnalyzer.Analysis analysis;
        private long elapsedMs;

        void addStep(String parser, String state, long ms) {
            steps.add(parser + ":" + state + "(" + ms + "ms)");
        }

        public String finalParser() {
            return result == null ? "none" : result.getParser();
        }

        /** 是否用了 MinerU（= 发生了升级） */
        public boolean upgraded() {
            return "mineru".equals(finalParser());
        }
    }
}
