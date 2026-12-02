package com.buildcloud.ai.service.doc.pdf;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * MinerU PDF 解析器（W8，plan-sp-rag-optimization P9）
 *
 * <h3>为什么需要它</h3>
 * <p>{@link PdfBoxPdfParser} 的表格识别是**启发式**（靠多空格猜列），准确率有限。
 * MinerU 用**版面分析模型**做视觉级检测，能识别：</p>
 * <ul>
 *   <li>表格边界与结构（输出 Markdown 表格）</li>
 *   <li>跨页表格合并</li>
 *   <li>公式（LaTeX）</li>
 *   <li>图片位置</li>
 *   <li>扫描件 OCR</li>
 * </ul>
 *
 * <h3>实现方式：调用外部 CLI</h3>
 * <p>MinerU 是 Python 项目。集成方式有三种，本项目选**进程调用 CLI**：</p>
 * <table>
 *   <tr><th>方式</th><th>优点</th><th>缺点</th></tr>
 *   <tr><td><b>CLI 进程调用</b>（本类）</td><td>零 Java 依赖、隔离性好、崩溃不影响主进程</td>
 *       <td>启动开销、需管理子进程</td></tr>
 *   <tr><td>HTTP 服务</td><td>调用快</td><td>要额外起服务、要管健康检查</td></tr>
 *   <tr><td>Docker</td><td>环境隔离</td><td><b>官方明说非 NVIDIA GPU 的 Docker 方案待更新</b></td></tr>
 * </table>
 *
 * <h3>关键踩坑（已在前置验证中确认）</h3>
 * <ol>
 *   <li>MinerU 4.x 的 CLI 是 <b>{@code mineru-kit parse}</b>，不是 2.x 的 {@code mineru -p}；</li>
 *   <li>{@code mineru parse} 需要先启本地服务（{@code mineru server start}），
 *       而 <b>{@code mineru-kit} 是无状态转换</b>，不需要服务；</li>
 *   <li>数据目录默认在 {@code ~/.mineru}，Windows 沙箱可能拒绝写入 →
 *       必须设 <b>{@code MINERU_HOME}</b> 指向可写目录；</li>
 *   <li>模型下载走 HuggingFace 缓存，同样要设 <b>{@code HF_HOME}</b>。</li>
 * </ol>
 *
 * <h3>为什么默认不启用</h3>
 * <p>MinerU 解析一页约 2~3 秒（GPU）或 10+ 秒（CPU），79 页文档要几分钟。
 * 这个代价不适合在线请求，应放在**异步管道**里。所以本类由配置开关控制，
 * 且上层必须能处理「MinerU 不可用 → 降级到 PDFBox」。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class MinerUPdfParser implements PdfParser {

    /**
     * MinerU CLI 候选路径（按顺序探测）
     *
     * <p>为什么要多路径：Maven 测试的工作目录是**模块目录**
     * （{@code buildcloud-module-ai/buildcloud-module-ai-server}），
     * 而 CLI 装在**项目根目录**的 {@code .mineru} 下。写死一个相对路径必然找不到（W8 实测踩到）。
     * 这里用「向上回溯找项目根」+ 环境变量覆盖的方式解决。</p>
     */
    private static final String[] CLI_CANDIDATES = {
            ".mineru/Scripts/mineru-kit.exe",
            "../.mineru/Scripts/mineru-kit.exe",
            "../../.mineru/Scripts/mineru-kit.exe",
            "../../../.mineru/Scripts/mineru-kit.exe",
            "../../../../.mineru/Scripts/mineru-kit.exe",
    };

    /** 环境变量覆盖（优先级最高） */
    private static final String ENV_CLI = "MINERU_CLI";

    /** 单次解析超时（秒）：79 页 GPU 约需 4 分钟，留足余量 */
    private static final int DEFAULT_TIMEOUT_SECONDS = 600;

    /** 临时工作目录（在项目 data 下，已 gitignore） */
    private static final String WORK_DIR = "data/mineru-work";

    @Override
    public PdfParseResult parse(byte[] content, String fileName) throws PdfParseException {
        long start = System.currentTimeMillis();
        PdfParseResult result = new PdfParseResult();
        result.setParser("mineru");

        Path cliPath = resolveCli();
        if (cliPath == null) {
            throw new PdfParseException("MinerU CLI 不存在：" + cliPath
                    + "（安装：uv venv .mineru --python 3.12 && uv pip install -U \"mineru>=4.0,<5\"；"
                    + "或用环境变量 MINERU_CLI 指定路径）");
        }

        Path workDir = Paths.get(WORK_DIR).toAbsolutePath();
        Path inputFile = null;
        try {
            Files.createDirectories(workDir);
            // 写入临时 PDF
            inputFile = Files.createTempFile(workDir, "mineru-in-", ".pdf");
            Files.write(inputFile, content);

            Path outputDir = Files.createTempDirectory(workDir, "mineru-out-");

            // 构造命令：mineru-kit parse <input> -o <output> --tier flash -f markdown
            List<String> cmd = new ArrayList<>();
            cmd.add(cliPath.toString());
            cmd.add("parse");
            cmd.add(inputFile.toString());
            cmd.add("-o");
            cmd.add(outputDir.toString());
            cmd.add("--tier");
            cmd.add("flash");     // flash 档 CPU 可跑，速度最快
            cmd.add("-f");
            cmd.add("markdown");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            // **关键**：把 MinerU 的数据目录指向项目内，绕开 Windows 沙箱对 ~/.mineru 的写入限制
            pb.environment().put("MINERU_HOME", workDir.resolve("home").toString());
            pb.environment().put("HF_HOME", workDir.resolve("hf").toString());
            pb.environment().put("HUGGINGFACE_HUB_CACHE", workDir.resolve("hf/hub").toString());
            // 关闭遥测（离线环境友好）
            pb.environment().put("MINERU_TELEMETRY", "0");
            pb.redirectErrorStream(true);
            Files.createDirectories(workDir.resolve("home"));
            Files.createDirectories(workDir.resolve("hf/hub"));

            log.info("[parse][MinerU 启动] fileName={} fileSize={}KB", fileName, content.length / 1024);
            Process process = pb.start();

            // 异步读输出（避免 stdout 缓冲区满导致子进程阻塞——这是经典死锁）
            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (var in = process.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                        synchronized (output) {
                            output.append(chunk);
                            // 只保留尾部（日志可能刷屏）
                            if (output.length() > 20_000) {
                                output.delete(0, output.length() - 20_000);
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // 进程结束时的流关闭异常，忽略
                }
            });
            reader.setDaemon(true);
            reader.start();

            boolean finished = process.waitFor(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new PdfParseException("MinerU 解析超时（>" + DEFAULT_TIMEOUT_SECONDS + "s）：" + fileName);
            }
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String tail = tail(output.toString(), 800);
                throw new PdfParseException("MinerU 解析失败（exit=" + exitCode + "）：" + tail);
            }

            // 查找输出的 markdown 文件（MinerU 输出文件名与原文件同名）
            Path mdFile = findMarkdown(outputDir);
            if (mdFile == null) {
                throw new PdfParseException("MinerU 未产出 markdown 文件，输出目录：" + outputDir
                        + "，日志尾部：" + tail(output.toString(), 500));
            }
            String markdown = Files.readString(mdFile, StandardCharsets.UTF_8);

            result.setContent(markdown);
            result.setFormat("markdown");
            result.setCharCount(markdown.length());
            // 统计 Markdown 表格数量（行首为 | 的连续块）
            result.setTableCount(countMarkdownTables(markdown));
            // 标题层级 → 结构化
            boolean hasHeadings = markdown.lines().anyMatch(l -> l.matches("^#{1,6}\\s+.*"));
            result.setStructured(hasHeadings && !markdown.isBlank());
            result.setGarbledRatio(computeGarbledRatio(markdown));
            result.setPageCount(extractPageCount(markdown));
            result.setElapsedMs(System.currentTimeMillis() - start);

            log.info("[parse][MinerU 完成] {} → {}", fileName, result.summary());
            return result;

        } catch (IOException e) {
            throw new PdfParseException("MinerU 调用 IO 异常：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PdfParseException("MinerU 解析被中断", e);
        } finally {
            // 清理临时输入文件（输出目录保留，便于排查；后续可加定期清理）
            if (inputFile != null) {
                try {
                    Files.deleteIfExists(inputFile);
                } catch (IOException ignored) {
                    // 清理失败不影响结果
                }
            }
        }
    }

    /** 递归查找输出目录里的 .md 文件 */
    private Path findMarkdown(Path dir) throws IOException {
        try (var stream = Files.walk(dir, 3)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".md"))
                    .findFirst()
                    .orElse(null);
        }
    }

    /** 统计 Markdown 表格数（连续的 | 行算一个表） */
    private int countMarkdownTables(String markdown) {
        int count = 0;
        boolean inTable = false;
        for (String line : markdown.split("\n")) {
            boolean isTableRow = line.trim().startsWith("|");
            if (isTableRow && !inTable) {
                count++;
                inTable = true;
            } else if (!isTableRow) {
                inTable = false;
            }
        }
        return count;
    }

    /** 从 Markdown 里找页码标记（MinerU 可能保留 page 标记） */
    private Integer extractPageCount(String markdown) {
        // MinerU 的 markdown 输出通常不含总页数，返回 null
        return null;
    }

    private double computeGarbledRatio(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int total = 0;
        int bad = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
            if ((c >= 0xE000 && c <= 0xF8FF) || c == '\uFFFD' || (c < 0x20 && c != '\n' && c != '\t')) {
                bad++;
            }
        }
        return total == 0 ? 0 : (double) bad / total;
    }

    private String tail(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(s.length() - max);
    }

    @Override
    public String format() {
        return "markdown";
    }

    @Override
    public String name() {
        return "mineru";
    }

    /** 检查 MinerU 是否可用（供上层决定是否走这条路径） */
    public boolean isAvailable() {
        return resolveCli() != null;
    }

    /**
     * 解析出可用的 CLI 路径
     *
     * <p>优先级：环境变量 {@code MINERU_CLI} → 候选相对路径依次探测</p>
     *
     * @return CLI 绝对路径；都找不到时返回 null
     */
    Path resolveCli() {
        String envCli = System.getenv(ENV_CLI);
        if (envCli != null && !envCli.isBlank()) {
            Path p = Paths.get(envCli).toAbsolutePath();
            return Files.exists(p) ? p : null;
        }
        for (String candidate : CLI_CANDIDATES) {
            Path p = Paths.get(candidate).toAbsolutePath().normalize();
            if (Files.exists(p)) {
                return p;
            }
        }
        return null;
    }
}
