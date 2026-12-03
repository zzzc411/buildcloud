package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 会话消息 Response VO（W8-P12，P2）
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - AI 会话消息 Response VO")
@Data
public class ChatMessageRespVO {

    @Schema(description = "消息编号", example = "1")
    private Long id;

    @Schema(description = "角色：user / assistant", example = "assistant")
    private String role;

    @Schema(description = "正文", example = "混凝土浇筑完成后应在12小时内开始养护。")
    private String content;

    @Schema(description = "是否拒答", example = "false")
    private Boolean rejected;

    @Schema(description = "拒答原因")
    private String rejectReason;

    @Schema(description = "耗时（毫秒）", example = "651")
    private Integer latencyMs;

    @Schema(description = "创建时间")
    private LocalDateTime createTime;
}
