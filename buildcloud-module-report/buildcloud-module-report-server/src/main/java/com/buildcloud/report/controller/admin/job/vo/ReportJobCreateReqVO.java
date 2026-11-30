package com.buildcloud.report.controller.admin.job.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 管理后台 - 创建导出任务 Request VO
 *
 * ========== 为什么只收 reportType + queryParams 两个字段 ==========
 *
 * 报表类型决定参数的**结构**（项目成本看项目/时间；材料消耗还要物料；收付款要看方向），
 * 若把每个参数都拍平成 VO 字段，每加一种报表就要改一次对外开放的接口签名。
 * 用一段 JSON 承载查询参数，接口签名稳定，参数的校验在 Service 里按类型做
 * （见 {@code ReportQueryParamsParser}），非法参数返回 1-103-010-003。
 *
 * 代价：Swagger 上看到的 queryParams 是 "一段 JSON"，使用者需要看文档才知道怎么写。
 * 这是刻意的取舍——本项目报表只有 3 类，参数结构简单，用 JSON 换接口稳定是划算的。
 *
 * 安全：本字段**不参与任何 SQL 拼接**（参数最终以类型化对象的属性进入 MyBatis 预编译参数），
 * 因此不存在注入风险；解析失败只会得到 400 类错误码（§7.2 的 1-103-010-003）。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 创建导出任务 Request VO")
@Data
public class ReportJobCreateReqVO {

    @Schema(description = "报表类型：1-项目成本明细 2-材料消耗明细 3-收付款明细",
            requiredMode = Schema.RequiredMode.REQUIRED, example = "1")
    private Integer reportType;

    @Schema(description = "查询参数（JSON；可空 = 全部数据）",
            example = "{\"projectId\":1,\"beginTime\":\"2026-11-01 00:00:00\",\"endTime\":\"2026-11-30 23:59:59\"}")
    private String queryParams;

    @Schema(description = "备注（仅用于日志与通知文案，不落库）")
    private String remark;

}
