package com.buildcloud.report.service.export;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.infra.api.file.FileApi;
import cn.iocoder.yudao.module.infra.api.file.dto.FileCreateReqDTO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.enums.ReportTypeEnum;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 导出文件上传（写入对象存储；本 Phase 经基座 {@link FileApi} → infra 的 MinIO）
 *
 * ========== 为什么用基座 FileApi，而不是自己接 MinIO 客户端 ==========
 *
 * 1. **存储形态由基座配置决定**（local/minio/s3/db 多实现，{@code yudao.storage.*}）。
 *    报表如果自己 new 一个 MinioClient，就等于把"用不用对象存储"写死进报表模块：
 *    换存储后端要改两个服务，而它们之间还多了一份重复的凭据配置（R-1 风险面翻倍）。
 * 2. FileApi 返回的是**基座口径的完整访问 URL**（含 {@code yudao.storage.minio.domain} 前缀），
 *    前端与站内信直接可用；自己拼 URL 要和 infra 的 path 规则对齐，那是最容易漂移的东西。
 *
 * ========== 已知取舍：{@code byte[]} 会整份进堆 ==========
 *
 * 基座 {@code FileApi} 的契约只有 {@code FileCreateReqDTO.content}（byte[]）一种入参——
 * 它在 infra 侧已经把 {@code FileService} 的流式重载屏蔽掉了。所以本 Phase 上传是
 * **"把整个 xlsx 读进 byte[] 再传"**：
 * <ul>
 *   <li>堆峰值 ≈ 文件大小（100 万行 ≈ 几十~两百 MB 的 xlsx），并且是**一次性**的，不随行数线性累积；</li>
 *   <li>SQL 侧与 Excel 侧已是流式（见 {@link ReportExcelStreamWriter}），所以 OOM 风险的主战场已经解决；</li>
 *   <li>若将来要彻底消除这次峰值：给 infra-api 增加一个 {@code createFile(InputStream, size, ...)}
 *       的 RPC 重载（infra 的 FileService 已有该重载，只差 RPC 契约）——属于改基座契约，
 *       按 AGENTS R-2 需先记 ADR，本 Phase 不做，已登记在 design-async-report.md「已知限制」。</li>
 * </ul>
 *
 * ========== 目录与文件名的隔离 ==========
 *
 * 目录：{@code report/{租户}/yyyyMM/{类型码}}，文件名 {@code 任务号.xlsx}。理由：
 * <ul>
 *   <li>按租户分段：多租户下即便 URL 泄漏也不会混在一起，运维能按租户清理；</li>
 *   <li>按月份分段：便于"文件过期清理"按前缀批量删（见设计文档「线上问题」）；</li>
 *   <li>文件名用**任务号**而不是用户传的名字：任务号不可枚举（含随机段），且天然唯一。</li>
 * </ul>
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class ReportFileStorage {

    /**
     * 文件目录根（infra 会把该目录拼到 URL 里）
     */
    static final String DIR_ROOT = "report";

    /**
     * xlsx 的 MIME 类型
     */
    static final String CONTENT_TYPE_XLSX =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    /**
     * 目录日期格式（按月分段）
     */
    private static final DateTimeFormatter MONTH_FORMAT = DateTimeFormatter.ofPattern("yyyyMM");

    @Resource
    private FileApi fileApi;

    /**
     * 上传导出文件并返回可下载 URL
     *
     * @param job  任务（取任务号、租户、类型）
     * @param file 本地临时文件
     * @return 完整访问 URL
     */
    public String upload(ReportJobDO job, File file) {
        ReportTypeEnum reportType = ReportTypeEnum.valueOf(job.getReportType());
        String typeCode = reportType == null ? "other" : reportType.getCode();
        String directory = DIR_ROOT + "/" + job.getTenantId() + "/"
                + LocalDate.now().format(MONTH_FORMAT) + "/" + typeCode;
        String fileName = job.getJobNo() + ".xlsx";
        byte[] content;
        try {
            content = Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            log.error("[upload][读取导出文件失败 path={}]", file.getAbsolutePath(), e);
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_FILE_WRITE_FAIL);
        }
        try {
            // ⚠️ 必须调**唯一的 RPC 方法** createFile(FileCreateReqDTO)：
            // FileApi 上那几个单参数/多参数的重载是 default 方法（内部会 getCheckedData() **就地抛异常**），
            // 它们只在**同进程**调用时可用；Feign 代理只对抽象方法生成 HTTP 调用，
            // default 方法不会被代理，调它等于在调用方本地执行——那样错误处理会绕过本类的日志与错误码。
            FileCreateReqDTO createReqDTO = new FileCreateReqDTO();
            createReqDTO.setName(fileName);
            createReqDTO.setDirectory(directory);
            createReqDTO.setType(CONTENT_TYPE_XLSX);
            createReqDTO.setContent(content);
            CommonResult<String> result = fileApi.createFile(createReqDTO);
            if (result == null || !CommonResult.isSuccess(result.getCode()) || StrUtil.isBlank(result.getData())) {
                log.error("[upload][上传导出文件失败 jobNo={} directory={} code={} msg={}]",
                        job.getJobNo(), directory,
                        result == null ? null : result.getCode(), result == null ? null : result.getMsg());
                throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_FILE_UPLOAD_FAIL);
            }
            log.info("[upload][上传成功 jobNo={} directory={} name={} bytes={} url={}]",
                    job.getJobNo(), directory, fileName, content.length, result.getData());
            return result.getData();
        } catch (ServiceException e) {
            // 之上已抛出的业务异常，原样上抛（不要被下面的 catch 包成"上传失败"丢了错误码语义）
            throw e;
        } catch (Exception e) {
            log.error("[upload][调用 FileApi 异常 jobNo={} directory={}]", job.getJobNo(), directory, e);
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_FILE_UPLOAD_FAIL);
        }
    }

}
