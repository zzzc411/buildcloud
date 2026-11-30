package com.buildcloud.project.api.report.dto;

import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 报表明细查询条件 DTO（报表中心 → project 侧的只读查询入参，plan-w6 Phase 3）
 *
 * ========== 为什么查询条件要单独定义，而不是复用分页 VO ==========
 *
 * 管理后台的 {@code ContractPaymentRecordPageReqVO} 是给「人在界面上翻页」用的：
 * 它带 {@code PageParam}（pageNo/pageSize 上限 100），也带前端才用得上的展示维度。
 * 导出是**机器批量拉取**：一次要 5000 行、按 (createTime, id) 游标推进、
 * 不需要页码语义（深翻页 OFFSET 在百万行上会越翻越慢，见 spec §6.5）。
 * 两者的约束不同，混用会逼着导出侧每次都打到分页上限，或者反过来把游标语义泄漏给前端。
 *
 * 所以这里定义 RPC 专用的条件对象：
 * <ul>
 *   <li>只含**过滤**维度，不含页码；</li>
 *   <li>分页用游标（{@code lastCreateTime} + {@code lastId}），由报表侧逐页推进；</li>
 *   <li>{@code limit} 由调用方控制（缺省 5000），投影与索引都能按批量场景优化。</li>
 * </ul>
 *
 * ========== 游标为什么是 (createTime, id) 二元组 ==========
 *
 * createTime 是 datetime（秒级），同一秒内可能有多行；只用 createTime 做游标会漏行或重复行。
 * 加上主键 id 后 (createTime, id) 在表内唯一且可用索引定位，翻页是
 * {@code WHERE (create_time > ?) OR (create_time = ? AND id > ?)} —— 走索引的顺序扫描，
 * 与 OFFSET 无关，因此**越往后翻不会变慢**。这一条是异步导出不深翻页的核心（spec §6.5）。
 *
 * @author buildcloud
 */
@Data
public class ReportQueryCondDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 项目编号（null = 不限项目）
     */
    private Long projectId;

    /**
     * 创建时间区间左端（含），可空
     */
    private LocalDateTime beginTime;

    /**
     * 创建时间区间右端（含），可空
     */
    private LocalDateTime endTime;

    /**
     * 业务类型过滤（收付款：1-收款 2-付款；材料消耗：库存流水的 biz_type），可空
     */
    private Integer bizType;

    /**
     * 游标：上一页最后一行的创建时间（首页传 null）
     */
    private LocalDateTime lastCreateTime;

    /**
     * 游标：上一页最后一行的主键（首页传 null）
     */
    private Long lastId;

    /**
     * 单次拉取行数（缺省 {@link #DEFAULT_LIMIT}）
     *
     * 上限由实现方保护（见各 Rpc Controller），防止一次拉爆提供方内存——
     * 那是「把 OOM 从报表服务推给数据服务」，只是换了个地方炸。
     */
    private Integer limit;

    /**
     * 缺省批量大小：与导出侧"每批 5000 行"对齐
     */
    public static final int DEFAULT_LIMIT = 5000;

    /**
     * 取生效的批量大小（null / 非正数时回落到缺省值）
     *
     * 放在 DTO 上而不是各调用点各写一遍：导出、汇总、看板三处都调这个接口，
     * 缺省值只能有一个定义（否则某天有人改了导出侧不影响看板，数据就对不上了）。
     *
     * @return 生效的 limit
     */
    public int effectiveLimit() {
        return limit == null || limit <= 0 ? DEFAULT_LIMIT : limit;
    }

}
