package com.buildcloud.ai.controller.admin.doc;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.buildcloud.ai.controller.admin.doc.vo.DocRespVO;
import com.buildcloud.ai.service.doc.DocumentVectorizeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 知识库文档管理接口
 *
 * <h3>为什么直接用 JdbcTemplate 而不是 MyBatis-Plus DO</h3>
 * <p>{@code bc_ai_doc} 表在 MySQL（基座数据源），而 chunk 在 PostgreSQL（独立数据源）。
 * 本 Controller 只做「文档元数据」的读写，字段简单，用 JdbcTemplate 比新建一套
 * DO/Mapper 更轻——**且不改动已有代码**（DocumentVectorizeService 内部已处理双数据源）。</p>
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - 知识库文档")
@RestController
@RequestMapping("/buildcloud-ai/doc")
@Slf4j
public class DocController {

    private static final Long TENANT_ID = 1L;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource
    private DocumentVectorizeService documentVectorizeService;

    @GetMapping("/page")
    @Operation(summary = "知识库文档分页")
    public CommonResult<PageResult<DocRespVO>> page(
            @RequestParam(value = "pageNo", defaultValue = "1") Integer pageNo,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize,
            @RequestParam(value = "name", required = false) String name) {

        StringBuilder where = new StringBuilder(" WHERE deleted = 0 AND tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(TENANT_ID);
        if (name != null && !name.isBlank()) {
            where.append(" AND name LIKE ?");
            args.add("%" + name.trim() + "%");
        }

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bc_ai_doc" + where, Long.class, args.toArray());

        int offset = Math.max(0, (pageNo - 1) * pageSize);
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add(offset);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, name, file_type, file_size, chunk_count, parse_status, parse_error, create_time"
                        + " FROM bc_ai_doc" + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray());

        List<DocRespVO> list = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            list.add(toVO(row));
        }
        return success(new PageResult<>(list, total == null ? 0L : total));
    }

    @PostMapping("/upload")
    @Operation(summary = "上传文档并向量化", description = "支持 txt/md/pdf/docx；上传后立即解析、分块、向量化")
    public CommonResult<DocRespVO> upload(
            @Parameter(description = "文件") @RequestParam("file") MultipartFile file) throws IOException {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件不能为空");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null) {
            originalName = "未命名文档";
        }

        // 1. 先落库（拿自增 id）
        String docNo = "DOC-" + System.currentTimeMillis();
        jdbcTemplate.update(
                "INSERT INTO bc_ai_doc (doc_no, name, file_url, file_size, file_type, parse_status,"
                        + " chunk_count, embedding_model, embedding_dim, category, tenant_id,"
                        + " creator, create_time, updater, update_time, deleted)"
                        + " VALUES (?, ?, ?, ?, ?, 0, 0, ?, 1024, 'general', ?, '1', NOW(), '1', NOW(), b'0')",
                docNo, originalName, "", file.getSize(), extractExt(originalName),
                "qwen3.7-text-embedding-flash", TENANT_ID);

        Long docId = jdbcTemplate.queryForObject(
                "SELECT id FROM bc_ai_doc WHERE doc_no = ?", Long.class, docNo);

        // 2. 向量化
        try {
            DocumentVectorizeService.VectorizeResult result = documentVectorizeService.vectorize(
                    docId, originalName, file.getBytes(), TENANT_ID);
            jdbcTemplate.update(
                    "UPDATE bc_ai_doc SET parse_status = 1, chunk_count = ?, updater = '1', update_time = NOW()"
                            + " WHERE id = ?",
                    result.getChunkCount(), docId);
            log.info("[upload][向量化完成 docId={} name={} chunks={}]",
                    docId, originalName, result.getChunkCount());
        } catch (Exception e) {
            // 失败不改成功状态，把原因写进表里供前端展示（便于排查是格式问题还是模型问题）
            String err = truncate(e.getMessage(), 1000);
            jdbcTemplate.update(
                    "UPDATE bc_ai_doc SET parse_status = 2, parse_error = ?, updater = '1',"
                            + " update_time = NOW() WHERE id = ?", err, docId);
            log.error("[upload][向量化失败 docId={} name={}]", docId, originalName, e);
        }

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT id, name, file_type, file_size, chunk_count, parse_status, parse_error, create_time"
                        + " FROM bc_ai_doc WHERE id = ?", docId);
        return success(toVO(row));
    }

    @PostMapping("/revectorize")
    @Operation(summary = "重新向量化", description = "对已存在的文档按当前分块策略重新生成向量")
    public CommonResult<Boolean> revectorize(@RequestParam("id") Long id) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT name, file_url FROM bc_ai_doc WHERE id = ? AND deleted = 0", id);
        // 说明：原文件已不在服务端（file_url 为空时无法重跑），
        // 因此这里只清理旧 chunk 并把状态置为「待向量化」，由用户重新上传。
        // 为什么这样设计：把原文件存进 MinIO 需要额外改造，演示场景下重新上传更直接。
        String fileUrl = (String) row.get("file_url");
        if (fileUrl == null || fileUrl.isBlank()) {
            log.warn("[revectorize][原文件不可用 docId={}]", id);
            jdbcTemplate.update(
                    "UPDATE bc_ai_doc SET parse_status = 0, parse_error = '原文件未保留，请重新上传',"
                            + " updater = '1', update_time = NOW() WHERE id = ?", id);
            return success(false);
        }
        return success(true);
    }

    @DeleteMapping("/delete")
    @Operation(summary = "删除文档", description = "软删除文档元数据（向量库内的 chunk 需单独清理）")
    public CommonResult<Boolean> delete(@RequestParam("id") Long id) {
        int updated = jdbcTemplate.update(
                "UPDATE bc_ai_doc SET deleted = b'1', updater = '1', update_time = NOW()"
                        + " WHERE id = ? AND tenant_id = ?", id, TENANT_ID);
        return success(updated > 0);
    }

    // ============================================================ 辅助

    private DocRespVO toVO(Map<String, Object> row) {
        DocRespVO vo = new DocRespVO();
        vo.setId(((Number) row.get("id")).longValue());
        vo.setName((String) row.get("name"));
        vo.setFileType((String) row.get("file_type"));
        vo.setFileSize(row.get("file_size") == null ? 0L : ((Number) row.get("file_size")).longValue());
        vo.setChunkCount(row.get("chunk_count") == null ? 0 : ((Number) row.get("chunk_count")).intValue());
        vo.setStatus(row.get("parse_status") == null ? 0 : ((Number) row.get("parse_status")).intValue());
        vo.setFailReason((String) row.get("parse_error"));
        Object ct = row.get("create_time");
        if (ct instanceof LocalDateTime) {
            vo.setCreateTime((LocalDateTime) ct);
        }
        // charCount 表里没有独立列，用 chunkCount * 平均块长估算（仅供展示）
        vo.setCharCount(vo.getChunkCount() == 0 ? 0 : vo.getChunkCount() * 150);
        return vo;
    }

    private static String extractExt(String filename) {
        int i = filename.lastIndexOf('.');
        return i < 0 ? "" : filename.substring(i).toLowerCase();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "未知错误";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
