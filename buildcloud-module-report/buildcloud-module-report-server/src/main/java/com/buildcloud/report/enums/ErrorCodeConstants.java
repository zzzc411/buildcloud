package com.buildcloud.report.enums;

import cn.iocoder.yudao.framework.common.exception.ErrorCode;

/**
 * Report 报表域错误码枚举类
 *
 * report 模块使用 1-103-000-000 段（spec v1.2 §7.2 段位分配；AGENTS §4 错误码独立段位）；
 * 同仓对照：project 1-100-xxx / contract 1-101-xxx / material 1-102-xxx / ai 1-104-xxx。
 *
 * 段位内编号约定（按实体分组）：
 * - 010 段：导出任务（bc_report_job）—— 状态机非法迁移、任务不存在、重试耗尽；
 * - 020 段：数据源 RPC（project / material 的明细接口）—— 调用失败、返回体非成功；
 * - 030 段：文件产出（写入 Excel、上传对象存储）；
 * - 040 段：汇总查询（参数非法等）。
 *
 * 写法约束（与 material / project 模块完全一致）：
 * 1. 全部 {@code static final ErrorCode}，禁止魔法数字；
 * 2. message 是**给人看的**，要能直接说明"为什么不行、下一步怎么办"，
 *    不要写成 "error" / "failed"（运维在日志里只看到这句话）。
 *
 * @author buildcloud
 */
public interface ErrorCodeConstants {

    // ========== 导出任务 1-103-010-000 ==========
    ErrorCode REPORT_JOB_NOT_EXISTS = new ErrorCode(1_103_010_000, "导出任务不存在");
    ErrorCode REPORT_JOB_STATUS_ILLEGAL = new ErrorCode(1_103_010_001, "导出任务状态不允许该操作");
    ErrorCode REPORT_JOB_TYPE_UNSUPPORTED = new ErrorCode(1_103_010_002, "不支持的报表类型");
    ErrorCode REPORT_JOB_QUERY_PARAMS_INVALID = new ErrorCode(1_103_010_003, "查询参数不合法");
    /**
     * 重试次数耗尽
     *
     * 与 {@link #REPORT_JOB_STATUS_ILLEGAL} 分开的理由：一个是"调用时机不对"（可恢复，人重试即可），
     * 一个是"系统判定这个任务不该再自动重跑"（需要人看日志定位根因）。混用会让告警无法分级。
     */
    ErrorCode REPORT_JOB_RETRY_EXHAUSTED = new ErrorCode(1_103_010_004, "导出任务重试次数已用尽，请查看失败日志后人工重新发起");

    // ========== 数据源 RPC 1-103-020-000 ==========
    ErrorCode REPORT_DATA_SOURCE_RPC_FAIL = new ErrorCode(1_103_020_000, "报表数据源调用失败");
    ErrorCode REPORT_DATA_SOURCE_RPC_EMPTY = new ErrorCode(1_103_020_001, "报表数据源返回空响应");

    // ========== 文件产出 1-103-030-000 ==========
    ErrorCode REPORT_FILE_WRITE_FAIL = new ErrorCode(1_103_030_000, "导出文件写入失败");
    ErrorCode REPORT_FILE_UPLOAD_FAIL = new ErrorCode(1_103_030_001, "导出文件上传失败");

    // ========== 汇总查询 1-103-040-000 ==========
    ErrorCode REPORT_SUMMARY_PARAM_INVALID = new ErrorCode(1_103_040_000, "汇总查询时间区间不合法（开始时间不能晚于结束时间）");

}
