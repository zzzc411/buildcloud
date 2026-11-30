package com.buildcloud.report.enums;

/**
 * 报表类型枚举（spec v1.2 §5.4 报表域三类汇总 + 异步导出）
 *
 * ========== 为什么是枚举而不是魔法数字 ==========
 *
 * {@code bc_report_job.report_type} 这一列同时被三处消费：建任务时写入、
 * 导出执行器据此选数据源、看板/列表据此翻译成中文展示。三处各写一个 {@code case 1} 迟早会漂移
 * （最典型的是"建任务时 1=项目成本、执行时 1=材料消耗"，导出出来的文件标题与内容不符，
 * 而且不报错）。用枚举把这些绑定在一处，AGENTS §4「禁止魔法数字」也是这个要求。
 *
 * ========== 为什么 reportType 用 1/2/3 而不是 101/201/301 ==========
 *
 * 对应 spec §5.4 列举顺序（项目成本 / 材料消耗 / 收付款），从 1 起连续编号便于
 * 在 DDL 注释、前端下拉、日志里一眼对照；段位式编号（按域分段）在本模块只有 3 个值，
 * 带来的"预留空间"收益为零，反而多一层记忆负担。
 *
 * ========== 新增一种报表要改哪几处（把它当 checklist） ==========
 * 1. 本枚举加值；
 * 2. {@code ReportDataSourceRouter} 的 {@code switch} 加分支（IDE 与单测会逼你加，
 *    因为 switch 里对未知类型是抛 ServiceException，单测覆盖"未知类型"会红）；
 * 3. {@code 15-report-job.sql} 的列注释；
 * 4. 前端下拉与菜单权限（不在本 Phase 范围）。
 *
 * @author buildcloud
 */
public enum ReportTypeEnum {

    /**
     * 项目成本明细（数据源：project 服务 bc_project_cost，经 ProjectReportApi）
     */
    PROJECT_COST(1, "项目成本明细", "project-cost"),

    /**
     * 材料消耗明细（数据源：material 服务 bc_stock_log，经 MaterialReportApi）
     */
    MATERIAL_CONSUME(2, "材料消耗明细", "material-consume"),

    /**
     * 收付款明细（数据源：project 服务 bc_contract_payment_record，经 ProjectReportApi）
     */
    PAYMENT(3, "收付款明细", "payment");

    /**
     * 数据库存储值（bc_report_job.report_type）
     */
    private final Integer reportType;

    /**
     * 中文名称（日志 / 文件名 / 通知文案）
     */
    private final String name;

    /**
     * URL 与目录用的短标识（kebab-case，文件目录也用它）
     */
    private final String code;

    ReportTypeEnum(Integer reportType, String name, String code) {
        this.reportType = reportType;
        this.name = name;
        this.code = code;
    }

    public Integer getReportType() {
        return reportType;
    }

    public String getName() {
        return name;
    }

    public String getCode() {
        return code;
    }

    /**
     * 按存储值反查枚举
     *
     * @param reportType 存储值
     * @return 枚举；未知值返回 null（由调用方决定是抛错还是跳过）
     */
    public static ReportTypeEnum valueOf(Integer reportType) {
        if (reportType == null) {
            return null;
        }
        for (ReportTypeEnum item : values()) {
            if (item.reportType.equals(reportType)) {
                return item;
            }
        }
        return null;
    }

}
