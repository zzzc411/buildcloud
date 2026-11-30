package com.buildcloud.report.service.export;

/**
 * 报表数据源路由器（把"报表类型 + 查询参数"翻译成"数据源迭代器"，计划 plan-w6 Phase 3）
 *
 * ========== 这一层的存在意义 ==========
 *
 * 导出执行器的骨架（一遍遍取批次 → 写 Excel → 上传 → 通知）对三类报表**完全一样**，
 * 不同的是"数据从哪来、一行长什么样、Excel 有哪些列"。把差异收在一个接口后面，
 * 执行器就只有一条主干代码，也就只有一处需要保证"流式、不 OOM、断点可续"。
 *
 * 反过来说，如果三个执行器各写一遍，最可能发生的事是：其中一条某次改成了
 * `list.addAll(page)` 累加到内存里再一次性写，而这个缺陷只在数据量大时暴露。
 *
 * ========== 与数据源服务的关系（AGENTS R-2 精神的落地） ==========
 *
 * 实现类只通过 RPC（{@code ProjectReportApi} / {@code MaterialReportApi}）取数，
 * **不连 project / material 的库**。分片键（project_id）、库表拓扑、索引选择都在数据归属方内部处理，
 * 报表侧只看到"游标分页的明细行"。详见 {@code docs/architecture/design-async-report.md}。
 *
 * ========== 测试友好性 ==========
 *
 * 接口只有三个方法，且 {@link #open} 的入参是一个**纯值对象**（不依赖 Spring、
 * 不依赖 DB）。因此"10 万行流式写出不 OOM"可以被一个用内存数据源实现的单测覆盖，
 * 而不需要起 MySQL / MinIO / XXL-Job（那类测试在 CI 里往往被跳过 = 假绿，lessons L3-16）。
 *
 * @author buildcloud
 */
public interface ReportDataSource {

    /**
     * 打开一个**分批**数据源（不加载全量数据）
     *
     * @param projectId 项目编号（null = 不限项目；**分片任务一定会传**，见 design-async-report.md）
     * @return 迭代器：每次 {@link BatchIterator#nextBatch()} 返回至多 batchSize 行，
     *         返回 {@code null} 表示没有更多数据（**区分"空批"与"结束"**，见下）
     */
    BatchIterator open(Long projectId);

    /**
     * Excel 表头（列名，顺序即列序）
     *
     * @return 表头
     */
    java.util.List<String> headers();

    /**
     * 把一行数据转换成 Excel 的一行（与 {@link #headers()} 一一对应）
     *
     * @param row 明细行（由 {@link BatchIterator#nextBatch()} 产出）
     * @return 单元格值列表（允许 null，导出时落成空单元格）
     */
    java.util.List<Object> toCells(Object row);

    /**
     * 报表类型（用于日志与文件命名）
     *
     * @return 类型枚举
     */
    com.buildcloud.report.enums.ReportTypeEnum reportType();

    /**
     * 分批迭代器
     *
     * ========== 为什么 nextBatch 返回 null 表示结束，而不是空 list ==========
     *
     * "空批"在真实系统里是**正常现象**：某个项目一行流水都没有。如果约定"空 list = 结束"，
     * 那么一个空项目会让整片导出提前终止，后面的项目**静默丢失**——
     * 这种缺陷的典型表现是"导出文件比明细少了最后几个项目的数据"，而且导出的行数还"对得上"
     * （因为没人知道应该有更多行）。
     *
     * 所以：`null` = 真的结束了；`empty list` = 这一批没有行，继续调。
     * 执行器里对应 {@code if (batch == null) break;} —— 而不是 {@code if (batch.isEmpty()) break;}。
     */
    interface BatchIterator {

        /**
         * 取下批数据
         *
         * @return 至多 batchSize 行；{@code null} 表示已到末尾
         */
        java.util.List<?> nextBatch();

        /**
         * 已取出的总行数（日志/断点用）
         *
         * @return 行数
         */
        int fetchedRows();

        /**
         * 释放数据源持有的资源（实现里通常是置空游标；RPC 实现没有需要关闭的连接）
         */
        default void close() {
            // 默认无操作
        }
    }

    /**
     * 便捷方法：判断某报表类型的任务能否被本数据源处理（路由用）
     *
     * @param reportType 报表类型
     * @return 是否支持
     */
    default boolean supports(com.buildcloud.report.enums.ReportTypeEnum reportType) {
        return reportType() == reportType;
    }

    /**
     * 便于日志输出的人类可读描述（"项目成本明细（project 服务 bc_project_cost）"）
     *
     * @return 描述
     */
    default String describe() {
        return reportType().getName();
    }

}
