package com.buildcloud.ai.controller.admin.doc.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库文档 Response VO
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 知识库文档 Response VO")
@Data
public class DocRespVO {

    @Schema(description = "文档编号", example = "1")
    private Long id;

    @Schema(description = "文档名称", example = "混凝土结构工程施工质量验收规范.txt")
    private String name;

    @Schema(description = "文件类型", example = ".txt")
    private String fileType;

    @Schema(description = "文件大小（字节）", example = "8524")
    private Long fileSize;

    @Schema(description = "字符数", example = "4262")
    private Integer charCount;

    @Schema(description = "分块数", example = "44")
    private Integer chunkCount;

    /**
     * 文档状态
     *
     * <p>0=待向量化 / 1=已向量化 / 2=向量化失败。
     * 前端据此显示状态标签，并提供「重新向量化」按钮。</p>
     */
    @Schema(description = "状态：0-待向量化 1-已向量化 2-失败", example = "1")
    private Integer status;

    @Schema(description = "失败原因（status=2 时有值）")
    private String failReason;

    @Schema(description = "创建时间")
    private LocalDateTime createTime;
}
