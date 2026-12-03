package com.buildcloud.ai.controller.admin.qa.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * RAG 提问请求
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - RAG 提问 Request VO")
@Data
public class QaAskReqVO {

    @Schema(description = "用户问题", requiredMode = Schema.RequiredMode.REQUIRED,
            example = "混凝土浇筑后多久开始养护？")
    @NotBlank(message = "问题不能为空")
    @Size(max = 500, message = "问题长度不能超过 500 字")
    private String question;

    /**
     * 限定检索的文档范围
     *
     * <p>为空表示在全部知识库中检索。前端「按文档提问」时传具体 docId。</p>
     */
    @Schema(description = "限定检索的文档编号列表，为空表示全库检索")
    private List<Long> docIds;

    /**
     * 会话编号（多轮对话）
     *
     * <p>为空表示新建会话；非空表示接着该会话继续聊。
     * 前端从 `/qa/session/create` 拿到编号后，每轮都带上。</p>
     */
    @Schema(description = "会话编号，为空则新建会话")
    private Long sessionId;
}
