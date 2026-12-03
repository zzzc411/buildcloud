package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 会话摘要 Response VO（W8-P12，P2）
 *
 * <p>为什么不内嵌在 Controller 里：基座惯例是 VO 独立成文件，
 * 且 {@code MessageVO} 这类通用名内嵌会与其它模块的类名冲突，
 * 导致 Swagger 文档聚合时出现歧义。</p>
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - AI 会话摘要 Response VO")
@Data
public class ChatSessionRespVO {

    @Schema(description = "会话编号", example = "1")
    private Long id;

    @Schema(description = "会话业务编号", example = "SES-1796266309933")
    private String sessionNo;

    @Schema(description = "标题", example = "混凝土养护时间")
    private String title;

    @Schema(description = "消息条数", example = "4")
    private Integer messageCount;

    @Schema(description = "累计 token", example = "1542")
    private Integer totalTokens;

    @Schema(description = "创建时间")
    private LocalDateTime createTime;
}
