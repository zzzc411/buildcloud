package com.buildcloud.project.enums.cost;

/**
 * 项目成本类型常量（**放在 api 模块**，成本归集 RPC 契约的一部分）
 *
 * ========== 为什么这里只有常量，没有枚举 ==========
 * 服务端有完整枚举 {@code com.buildcloud.project.enums.project.ProjectCostTypeEnum}
 * （带 {@code ArrayValuable}、名称、校验方法），但它位于 **server** 模块——
 * 调用方（material）只依赖 project-**api**，看不到 server 里的类。
 *
 * 于是有两条路：
 * <pre>
 * ① 把整个枚举搬到 api：api 会被所有依赖方引入，枚举里的"名称/校验/ArrayValuable"
 *    属于服务端内部实现（前端下拉、参数校验），放 api 是过度暴露；
 * ② api 只放**约定值**（本类）：调用方只关心"材料成本是几号"，这正是 RPC 契约的最小面。
 * </pre>
 * 选 ②。两处的取值必须一致——由 server 侧单测
 * {@code ProjectCostServiceImplTest#testCostTypeConstant_matchesEnum} 断言，
 * 不是靠"记得同步"的纪律（那句纪律在 lessons 里已经失效过很多次）。
 *
 * @author buildcloud
 */
public interface ProjectCostTypeConstants {

    /**
     * 材料成本（本 Phase 唯一的写入类型：material 出库/退料）
     *
     * 必须等于 {@code ProjectCostTypeEnum.MATERIAL.getCostType()} = 1。
     */
    Integer MATERIAL = 1;

}
