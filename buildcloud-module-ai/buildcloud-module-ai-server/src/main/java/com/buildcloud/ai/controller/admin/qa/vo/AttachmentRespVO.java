package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 临时附件解析响应（W8-P15）
 *
 * <p>用户上传文件提问时，文件**不入知识库**，只解析成文本随本次提问一起发给模型。
 * 所以这里返回的是「解析后的纯文本」，前端再把它拼进问题里。</p>
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 临时附件解析 Response VO")
@Data
public class AttachmentRespVO {

    @Schema(description = "原始文件名", example = "施工方案.docx")
    private String fileName;

    @Schema(description = "字符数", example = "4280")
    private Integer charCount;

    @Schema(description = "解析后的文本（截断到上限，超出部分丢弃）", example = "第一章 总则\n本方案适用于...")
    private String text;

    @Schema(description = "是否被截断（文件过大时）", example = "false")
    private Boolean truncated;

    @Schema(description = "原始字符数（截断前）", example = "4280")
    private Integer originalCharCount;

    @Schema(description = "失败原因（解析失败时有值）")
    private String failReason;
}
