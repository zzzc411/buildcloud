package com.buildcloud.material.api.report.dto;

import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 材料消耗明细查询条件 DTO（报表中心 → material 侧的只读查询入参，plan-w6 Phase 3）
 *
 * 与 project 侧的 {@code ReportQueryCondDTO} **字段名保持一致**（projectId / beginTime / endTime /
 * lastCreateTime / lastId / limit），但**不共用同一个类**：
 * 两个服务的 api 包互不依赖（material-server 依赖 project-api 是特例，project 不能反过来依赖 material），
 * 共用会形成 api 包之间的环。保持"字段同名、类型同序"即可让报表侧的游标推进逻辑复用一套代码，
 * 而不必让数据源之间互相依赖。
 *
 * ========== 为什么 material 侧多一个 materialId ==========
 *
 * 材料消耗的天然下钻维度是物料（project 侧的成本是"项目 × 成本类型"，没有物料维度）。
 * 多一个可选过滤不影响游标语义：游标仍是 (createTime, id)。
 *
 * @author buildcloud
 */
@Data
public class MaterialConsumeQueryCondDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 项目编号（null = 不限项目）
     */
    private Long projectId;

    /**
     * 物料编号（null = 不限物料）
     */
    private Long materialId;

    /**
     * 流水创建时间区间左端（含），可空
     */
    private LocalDateTime beginTime;

    /**
     * 流水创建时间区间右端（含），可空
     */
    private LocalDateTime endTime;

    /**
     * 游标：上一页最后一行的创建时间（首页传 null）
     */
    private LocalDateTime lastCreateTime;

    /**
     * 游标：上一页最后一行的主键（首页传 null）
     */
    private Long lastId;

    /**
     * 单次拉取行数（缺省 {@link #DEFAULT_LIMIT}；上限由提供方截断）
     */
    private Integer limit;

    /**
     * 缺省批量大小：与导出侧"每批 5000 行"对齐
     */
    public static final int DEFAULT_LIMIT = 5000;

    /**
     * 取生效的批量大小（null / 非正数时回落到缺省值）
     *
     * @return 生效的 limit
     */
    public int effectiveLimit() {
        return limit == null || limit <= 0 ? DEFAULT_LIMIT : limit;
    }

}
