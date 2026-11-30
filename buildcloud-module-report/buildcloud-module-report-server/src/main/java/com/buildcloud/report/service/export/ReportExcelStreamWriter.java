package com.buildcloud.report.service.export;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.fesod.sheet.ExcelWriter;
import org.apache.fesod.sheet.FesodSheet;
import org.apache.fesod.sheet.support.ExcelTypeEnum;
import org.apache.fesod.sheet.write.builder.ExcelWriterSheetBuilder;
import org.apache.fesod.sheet.write.metadata.WriteSheet;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 流式 Excel 写入器（**本 Phase 的核心：百万行导出不 OOM**）
 *
 * ========== 一句话原理 ==========
 *
 * 用 Fesod（原 EasyExcel，捐赠 Apache 后的坐标）的 {@code inMemory(false)} 模式，
 * 它在内存里只保留 {@code rowAccessWindowSize} 行（默认 100），超出的行**已经写到磁盘临时文件**，
 * 最后原样拼装成 xlsx 包。因此堆占用与总行数**无关**，只与"窗口行数 + 当前批"有关。
 *
 * ========== 为什么不是 POI 的 XSSF（对比数字背后的原理） ==========
 *
 * XSSF 的 {@code XSSFWorkbook} 是**全内存对象树**：每个 cell 是一个对象，一行十几个 cell，
 * 一百万行就是上千万个对象常驻堆里。粗算：{@code Cell}+{@code Row}+{@code SharedStrings} 的
 * 单行开销在几百字节到 1KB 量级 → 百万行需要数 GB 堆，必然 OOM；而 SXSSF 同样是 POI 的类，
 * 只是把"已写过的行"落盘并丢弃，堆里只剩窗口（默认 100 行）。
 * 结论：**问题不在"Excel 库比 POI 好"，而在"是否用了流式窗口"**——XSSF vs SXSSF 才是分水岭，
 * Fesod/EasyExcel 的价值是把这个选择做成了默认值（{@code inMemory(false)} 是默认）。
 *
 * ========== 本类的三条硬约束 ==========
 *
 * 1. **绝不把 {@code data} 累加成一个大 List**：{@code doWrite(List)} 会把整个 list 挂在
 *    {@code WriteSheet} 状态里，直到 {@code finish()} 才释放 → 百万行照样 OOM。
 *    EasyExcel/Fesod 的标准写法只能是：`writeSheet` 复用 + 多次 `write(list)` 分批刷；
 * 2. **同一批数据写完即丢弃引用**：批内 list 在循环里重新赋值，不进入任何成员变量；
 * 3. **临时文件目录可配置**：百万行的 xlsx 临时文件可达数百 MB，落在系统盘会把盘写满
 *    （连带其他服务故障），所以 {@code buildcloud.report.temp-dir} 必须能指到大盘。
 *
 * ========== 为什么把"写文件"独立成一个组件（而不是写在执行器里） ==========
 *
 * 这样"10 万行不 OOM"能被一条**不依赖 MySQL/MinIO/XXL-Job** 的单测覆盖
 * （直接用内存数据源 + 临时目录），而不是靠集成测试——集成测试在 CI 里往往被跳过，
 * 于是"不 OOM"这条验收标准永远处于"看起来做了"的状态（lessons L3-16 的教训）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class ReportExcelStreamWriter {

    /**
     * 文件名前缀（临时文件；上传后即删）
     */
    private static final String TEMP_FILE_PREFIX = "buildcloud-report-";

    /**
     * 文件名后缀
     */
    private static final String TEMP_FILE_SUFFIX = ".xlsx";

    @Resource
    private ReportJobProperties reportJobProperties;

    /**
     * 流式写出一个 Excel 文件
     *
     * @param dataSource 数据源（分批提供行，**不会一次性加载**）
     * @param projectId  项目编号（null = 不限项目；分片任务一定传）
     * @param sheetName  sheet 名（报表名，Excel 限制 31 字符）
     * @param target     输出文件（由调用方创建/删除，便于测试用临时目录）
     * @return 写入结果（行数 + 文件字节数）
     */
    public WriteResult write(ReportDataSource dataSource, Long projectId, String sheetName, File target) {
        List<String> headers = dataSource.headers();
        int batchSize = Math.max(1, reportJobProperties.getBatchSize());
        int rowCount = 0;
        String unknownError = null;

        ExcelWriter excelWriter = null;
        try {
            // 关键：inMemory(false) —— 常规行落到磁盘临时文件，堆里只留窗口；
            // autoCloseStream(false) 由我们控制 close 时机（写在 try-finally 里，异常也能释放临时文件）
            excelWriter = FesodSheet.write(target)
                    .excelType(ExcelTypeEnum.XLSX)
                    .inMemory(Boolean.FALSE)
                    .autoCloseStream(Boolean.FALSE)
                    .build();
            // 表头：一次性写入（列数很小，不产生内存压力）
            // 用 dynamicHead 而不是 Class，是因为三类报表的列不同且表头来自运行时配置；
            // 用 List<List<String>> 形式可以让每一列独立成表头（单行表头）
            WriteSheet writeSheet = buildSheet(sheetName, headers);

            ReportDataSource.BatchIterator iterator = dataSource.open(projectId);
            try {
                List<?> batch = iterator.nextBatch();
                while (batch != null) {
                    // 空批：不写、不结束（空项目的合法情形）
                    if (!batch.isEmpty()) {
                        List<List<Object>> cells = new ArrayList<>(batch.size());
                        for (Object row : batch) {
                            cells.add(dataSource.toCells(row));
                        }
                        excelWriter.write(cells, writeSheet);
                        rowCount += cells.size();
                        // cells 出作用域即回收：这是"内存只与 batchSize 有关"的关键一行
                    }
                    log.debug("[write][已写入 {} 行（本批 {}）]", rowCount, batch.size());
                    batch = iterator.nextBatch();
                }
            } finally {
                iterator.close();
            }
            excelWriter.finish();
            excelWriter = null;
            return new WriteResult(rowCount, target.length());
        } catch (Exception e) {
            unknownError = e.getMessage();
            log.error("[write][流式写 Excel 失败 sheetName={} writtenRows={}]", sheetName, rowCount, e);
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_FILE_WRITE_FAIL);
        } finally {
            if (excelWriter != null) {
                // 异常路径：关闭 writer 才会清理 Fesod 的磁盘临时文件（否则 /tmp 会积累垃圾）
                try {
                    excelWriter.finish();
                } catch (Exception e) {
                    log.warn("[write][异常路径关闭 ExcelWriter 失败，避免临时文件残留失败 message={}]",
                            unknownError, e);
                }
            }
        }
    }

    /**
     * 流式写出到输出流（**用于"不落地临时文件"的场景**，例如直接上传到对象存储的管道）
     *
     * 注意：本 Phase 走"先写本地临时文件再整体上传"（见 design-async-report.md「为什么先落地」），
     * 本方法保留给需要管道化的场景，**必须由调用方保证输出流在 write 返回后仍可用**。
     *
     * @param dataSource 数据源
     * @param projectId  项目编号
     * @param sheetName  sheet 名
     * @param output     输出流（调用方负责关闭）
     * @return 写入结果（文件字节数为 -1，因为流式无法回溯统计）
     */
    public WriteResult write(ReportDataSource dataSource, Long projectId, String sheetName, OutputStream output) {
        List<String> headers = dataSource.headers();
        int rowCount = 0;
        ExcelWriter excelWriter = null;
        try {
            excelWriter = FesodSheet.write(output)
                    .excelType(ExcelTypeEnum.XLSX)
                    .inMemory(Boolean.FALSE)
                    .autoCloseStream(Boolean.FALSE)
                    .build();
            WriteSheet writeSheet = buildSheet(sheetName, headers);
            ReportDataSource.BatchIterator iterator = dataSource.open(projectId);
            try {
                List<?> batch = iterator.nextBatch();
                while (batch != null) {
                    if (!batch.isEmpty()) {
                        List<List<Object>> cells = new ArrayList<>(batch.size());
                        for (Object row : batch) {
                            cells.add(dataSource.toCells(row));
                        }
                        excelWriter.write(cells, writeSheet);
                        rowCount += cells.size();
                    }
                    batch = iterator.nextBatch();
                }
            } finally {
                iterator.close();
            }
            excelWriter.finish();
            excelWriter = null;
            return new WriteResult(rowCount, -1L);
        } catch (Exception e) {
            log.error("[write][流式写输出流失败 sheetName={} writtenRows={}]", sheetName, rowCount, e);
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_FILE_WRITE_FAIL);
        } finally {
            if (excelWriter != null) {
                try {
                    excelWriter.finish();
                } catch (Exception ignored) {
                    // 已记过主异常，这里不再放大
                }
            }
        }
    }

    /**
     * 构造 sheet（表头 + 列宽匹配）
     *
     * @param sheetName sheet 名
     * @param headers   表头
     * @return WriteSheet
     */
    private WriteSheet buildSheet(String sheetName, List<String> headers) {
        List<List<String>> head = new ArrayList<>(headers.size());
        for (String header : headers) {
            head.add(java.util.Collections.singletonList(header));
        }
        ExcelWriterSheetBuilder builder = FesodSheet.writerSheet(StrUtil.blankToDefault(sheetName, "sheet"))
                .head(head);
        return builder.build();
    }

    /**
     * 创建导出用的临时文件（目录由 {@code buildcloud.report.temp-dir} 决定）
     *
     * @return 临时文件（**调用方负责删除**，见执行器的 finally）
     * @throws IllegalStateException 无法创建临时文件
     */
    public File createTempFile() {
        try {
            String dir = reportJobProperties.getTempDir();
            if (StrUtil.isNotBlank(dir)) {
                File dirFile = new File(dir);
                if (!dirFile.exists() && !dirFile.mkdirs()) {
                    log.warn("[createTempFile][临时目录无法创建，回落到系统临时目录 dir={}]", dir);
                } else {
                    return File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, dirFile);
                }
            }
            return File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX);
        } catch (Exception e) {
            log.error("[createTempFile][创建导出临时文件失败 tempDir={}]", reportJobProperties.getTempDir(), e);
            throw new IllegalStateException("创建导出临时文件失败", e);
        }
    }

    /**
     * 删除临时文件（**吞掉异常**：删不掉不该让任务失败，只留 warn 让运维清盘）
     *
     * @param file 临时文件
     */
    public void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (Exception e) {
            log.warn("[deleteQuietly][导出临时文件删除失败，请人工清理 path={} size={}]",
                    file.getAbsolutePath(), file.length(), e);
        }
    }

    /**
     * 写入结果
     */
    public static class WriteResult {

        /**
         * 写入行数（不含表头）
         */
        private final int rows;

        /**
         * 文件字节数（流式输出时为 -1）
         */
        private final long bytes;

        public WriteResult(int rows, long bytes) {
            this.rows = rows;
            this.bytes = bytes;
        }

        public int getRows() {
            return rows;
        }

        public long getBytes() {
            return bytes;
        }
    }

}
