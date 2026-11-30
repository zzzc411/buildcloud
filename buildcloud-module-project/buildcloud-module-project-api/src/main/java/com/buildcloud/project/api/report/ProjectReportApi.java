package com.buildcloud.project.api.report;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.project.api.report.dto.PaymentReportRowDTO;
import com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import com.buildcloud.project.enums.ApiConstants;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

/**
 * 报表数据源 RPC 接口（project 侧提供，报表中心消费；plan-w6 Phase 3）
 *
 * ========== 为什么是「数据源」而不是「汇总结果」 ==========
 *
 * 报表中心需要的三类口径里，**项目成本**与**收付款**的明细在 project 库。两种做法：
 *
 * | 做法 | 谁算聚合 | 优点 | 缺点 |
 * | --- | --- | --- | --- |
 * | A. project 直接返回 SUM | project | 网络只传几行 | 口径散落：看板要「按类型/按月/按项目」多维度，每加一个维度就要改一次 project 的 RPC 契约与实现，project 被迫承载报表语义 |
 * | B. project 返回**分批明细**，报表中心聚合 | report | 口径只在一处（report 模块），看板加维度不改 project；聚合可流式做（不落地全量） | 多传数据；受 project 读性能与 limit 保护约束 |
 *
 * 本 Phase 选 **B**，理由与 material 侧给出的理由完全对称：报表域的错（口径、四舍五入、分片求和）
 * 只该在报表域被修，且必须能被报表域的单测覆盖。对应的代价在实现里做了对冲：
 * <ul>
 *   <li>接口按 {@code (createTime, id)} 游标分批，调用方流式聚合，**不一次性拉全量**；</li>
 *   <li>提供方强制 limit 上限（见 {@code ProjectReportRpcController}），避免被一次拉爆；</li>
 *   <li>只投影报表需要的列，不做 VO 全量映射。</li>
 * </ul>
 *
 * ========== 这条 RPC 与 project 侧 Seata 参与方接口的关系 ==========
 *
 * 与 {@code ProjectCostApi#accumulateCost} **方向相反、用途不同、事务语义完全不同**：
 * 那个是 material 在 {@code @GlobalTransactional} 里**写** project（参与方）；
 * 本接口是 report 在**只读**链路上拉 project 的明细（无事务、幂等、可重试）。
 * 两者共用 {@code ApiConstants.NAME} 与 {@code PREFIX}，但路径段不同，不会互相干扰。
 * 本接口**绝不能**参与全局事务：报表读被卷进写事务只会拖长锁持有时间。
 *
 * @author buildcloud
 */
@FeignClient(name = ApiConstants.NAME)
public interface ProjectReportApi {

    /**
     * 分批拉取项目成本明细（bc_project_cost，项目 × 成本类型 一行）
     *
     * @param cond 过滤 + 游标条件（{@code lastCreateTime}/{@code lastId} 为 null 表示取第一页）
     * @return 统一响应；data 为按 (createTime, id) 升序的明细行，行数小于 limit 即表示已到末尾
     */
    @PostMapping(ApiConstants.PREFIX + "/report/project-cost/page")
    CommonResult<List<ProjectCostReportRowDTO>> getProjectCostPage(@RequestBody ReportQueryCondDTO cond);

    /**
     * 分批拉取收付款明细（bc_contract_payment_record 逐笔流水）
     *
     * @param cond 过滤 + 游标条件
     * @return 统一响应；data 为按 (createTime, id) 升序的明细行
     */
    @PostMapping(ApiConstants.PREFIX + "/report/payment/page")
    CommonResult<List<PaymentReportRowDTO>> getPaymentPage(@RequestBody ReportQueryCondDTO cond);

}
