package com.buildcloud.report.service.summary;

import com.buildcloud.report.controller.admin.summary.vo.DashboardRespVO;
import com.buildcloud.report.controller.admin.summary.vo.MaterialConsumeSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.PaymentSummaryRespVO;
import com.buildcloud.report.controller.admin.summary.vo.ProjectCostSummaryRespVO;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 汇总查询 Service（三类汇总 + 看板聚合；spec §5.4）
 *
 * 数据来源与精度口径见实现类 {@link ReportSummaryServiceImpl} 类注释。
 *
 * @author buildcloud
 */
public interface ReportSummaryService {

    /**
     * 项目成本汇总
     *
     * @param query 查询条件
     * @return 汇总（总额 + 按成本类型 + 按项目）
     */
    ProjectCostSummaryRespVO summaryProjectCost(SummaryQuery query);

    /**
     * 材料消耗汇总
     *
     * @param query 查询条件
     * @return 汇总（消耗总量 + 冲回量 + 按物料 + 按项目）
     */
    MaterialConsumeSummaryRespVO summaryMaterialConsume(SummaryQuery query);

    /**
     * 收付款汇总
     *
     * @param query 查询条件
     * @return 汇总（收款 + 付款 + 净额 + 按项目）
     */
    PaymentSummaryRespVO summaryPayment(SummaryQuery query);

    /**
     * 看板聚合（一次返回三类 + 关键指标）
     *
     * @param query 查询条件
     * @return 看板数据
     */
    DashboardRespVO dashboard(SummaryQuery query);

    /**
     * 汇总查询条件（Service 内部值对象，不对外暴露成 VO——Controller 层用 @RequestParam 组装）
     */
    @Data
    class SummaryQuery {

        /**
         * 项目编号（null = 不限）
         */
        private Long projectId;

        /**
         * 物料编号（仅材料消耗使用）
         */
        private Long materialId;

        /**
         * 收付类型（仅收付款使用：1-收款 2-付款）
         */
        private Integer bizType;

        /**
         * 开始时间（含）
         */
        private LocalDateTime beginTime;

        /**
         * 结束时间（含）
         */
        private LocalDateTime endTime;

    }

}
