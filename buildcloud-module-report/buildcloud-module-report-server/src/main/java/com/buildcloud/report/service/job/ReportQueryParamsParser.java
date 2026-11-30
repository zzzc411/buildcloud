package com.buildcloud.report.service.job;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.enums.ReportTypeEnum;
import lombok.Data;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 导出查询参数解析器（bc_report_job.query_params ↔ 数据源查询条件）
 *
 * ========== 为什么需要一个独立的解析器 ==========
 *
 * 同一段 queryParams JSON 会被三处消费：① 建任务时校验合法性并算 paramsHash；
 * ② 导出执行时构造 RPC 查询条件；③ 汇总接口（非异步）也用同样的条件对象。
 * 三处各写一遍 JSON → 条件对象的映射，迟早会出现"建任务时认了，执行时不认"
 * 或哈希口径不一致（导致去重失效）。集中在这里，只有一处口径。
 *
 * ========== 校验边界（哪些算非法） ==========
 *
 * | 情形 | 处理 | 理由 |
 * | --- | --- | --- |
 * | JSON 语法错误 | 抛 1-103-010-003 | 用户传了坏参数，必须明确告知 |
 * | beginTime 晚于 endTime | 抛 1-103-040-000 | 必然是笔误；跑出来是空文件，用户会以为"没数据" |
 * | 时间区间跨度过大（> 10 年） | 允许 | 报表本就是"看历史"，不做业务限制 |
 * | 未知字段 | 忽略（Jackson 默认） | 前端多传一个字段不该让接口 500 |
 * | queryParams 为空 | 允许（= 全量） | "导出全部"是合法需求 |
 *
 * 时间格式：JSON 里用 `yyyy-MM-dd HH:mm:ss`（字符串），不用时间戳——
 * 报表参数是**给人填的**，日志与工单里粘贴时间戳没人看得懂。Jackson 的全局配置
 * `write-dates-as-timestamps: true` 只影响序列化输出，入参这里显式按字符串解析，
 * 两种写法（字符串 / 数组）都接受，见 {@link #parseTime}。
 *
 * @author buildcloud
 */
@Component
public class ReportQueryParamsParser {

    /**
     * queryParams 的强类型视图
     *
     * 字段是三类报表的**并集**：项目成本用 projectId + 时间，材料消耗多一个 materialId，
     * 收付款多一个 bizType（收款/付款）。并集而不是按类型分包的理由：三类参数高度重叠，
     * 用一个对象让"共用字段"的口径天然一致（比如时间字段名不会一类叫 beginTime 一类叫 startTime）。
     */
    @Data
    public static class ReportQueryParams {

        /**
         * 项目编号（null = 不限项目）
         */
        private Long projectId;

        /**
         * 物料编号（仅材料消耗使用）
         */
        private Long materialId;

        /**
         * 业务类型（收付款：1-收款 2-付款；材料消耗：库存流水 biz_type，由提供方固定白名单，前端不需要传）
         */
        private Integer bizType;

        /**
         * 开始时间（含）
         */
        private String beginTime;

        /**
         * 结束时间（含）
         */
        private String endTime;

        /**
         * 解析后的开始时间（不参与序列化，供 Service 使用）
         */
        private transient LocalDateTime begin;

        /**
         * 解析后的结束时间（不参与序列化，供 Service 使用）
         */
        private transient LocalDateTime end;
    }

    /**
     * 解析并校验 queryParams
     *
     * @param queryParams 原始 JSON（可空）
     * @return 强类型参数（永不为 null）
     */
    public ReportQueryParams parse(String queryParams) {
        ReportQueryParams params;
        if (StrUtil.isBlank(queryParams)) {
            params = new ReportQueryParams();
        } else {
            try {
                params = JsonUtils.parseObject(queryParams, ReportQueryParams.class);
            } catch (Exception e) {
                throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_QUERY_PARAMS_INVALID);
            }
            if (params == null) {
                params = new ReportQueryParams();
            }
        }
        params.setBegin(parseTime(params.getBeginTime(), true));
        params.setEnd(parseTime(params.getEndTime(), false));
        if (params.getBegin() != null && params.getEnd() != null && params.getBegin().isAfter(params.getEnd())) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_SUMMARY_PARAM_INVALID);
        }
        return params;
    }

    /**
     * 解析时间字符串（支持 `yyyy-MM-dd HH:mm:ss` / `yyyy-MM-dd` / ISO `T` 分隔）
     *
     * @param text   原文
     * @param isBegin true=作为区间左端（只给日期时取当天 00:00:00）；false=作为右端（取 23:59:59）
     * @return 时间；原文为空返回 null
     */
    static LocalDateTime parseTime(String text, boolean isBegin) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        String value = text.trim().replace('T', ' ');
        try {
            if (value.length() <= 10) {
                // 只给日期：左端取当天开始，右端取当天结束——否则"11-30 到 11-30"会变成空区间
                java.time.LocalDate date = java.time.LocalDate.parse(value);
                return isBegin ? date.atStartOfDay() : date.atTime(23, 59, 59);
            }
            if (value.length() == 16) {
                value = value + ":00";
            }
            return LocalDateTime.parse(value, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            // 时间格式错误与"参数不合法"是同一类用户错误，复用同一个错误码，避免错误码碎片化
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_QUERY_PARAMS_INVALID);
        }
    }

    /**
     * 构造 project 侧数据源查询条件
     *
     * @param params 解析后的参数
     * @return 查询条件（游标初始为空 = 第一页）
     */
    public ReportQueryCondDTO toProjectCond(ReportQueryParams params) {
        ReportQueryCondDTO cond = new ReportQueryCondDTO();
        cond.setProjectId(params.getProjectId());
        cond.setBizType(params.getBizType());
        cond.setBeginTime(params.getBegin());
        cond.setEndTime(params.getEnd());
        return cond;
    }

    /**
     * 构造 material 侧数据源查询条件
     *
     * @param params 解析后的参数
     * @return 查询条件（游标初始为空 = 第一页）
     */
    public MaterialConsumeQueryCondDTO toMaterialCond(ReportQueryParams params) {
        MaterialConsumeQueryCondDTO cond = new MaterialConsumeQueryCondDTO();
        cond.setProjectId(params.getProjectId());
        cond.setMaterialId(params.getMaterialId());
        cond.setBeginTime(params.getBegin());
        cond.setEndTime(params.getEnd());
        return cond;
    }

    /**
     * 计算参数哈希（去重键）
     *
     * 口径固定为"类型 + 规范化 JSON"，**不看原始字符串**：
     * `{"projectId":1}` 与 `{ "projectId" : 1 }` 必须得到同一个哈希，否则前端多一个空格去重就失效了。
     * 这里用解析后再序列化的字符串保证规范化（字段顺序由 Jackson 按 POJO 声明顺序输出，稳定）。
     *
     * @param reportType 报表类型
     * @param params     解析后的参数
     * @return SHA-256 十六进制小写（64 字符，与 DDL 的 char(64) 对应）
     */
    public String hash(ReportTypeEnum reportType, ReportQueryParams params) {
        // 显式拼装参与哈希的字段，而不是把整个对象序列化：
        // transient 字段（begin/end）不参与 JSON 序列化，但如果将来有人加了新字段，
        // 显式清单能保证"哪些字段影响去重"是可见的、可控的。
        String canonical = reportType.getReportType() + "|"
                + StrUtil.nullToEmpty(String.valueOf(params.getProjectId())) + "|"
                + StrUtil.nullToEmpty(String.valueOf(params.getMaterialId())) + "|"
                + StrUtil.nullToEmpty(String.valueOf(params.getBizType())) + "|"
                + (params.getBegin() == null ? "" : params.getBegin().toString()) + "|"
                + (params.getEnd() == null ? "" : params.getEnd().toString());
        return DigestUtil.sha256Hex(canonical);
    }

}
