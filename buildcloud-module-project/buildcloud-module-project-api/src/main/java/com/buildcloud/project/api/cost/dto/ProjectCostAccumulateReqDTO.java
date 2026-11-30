package com.buildcloud.project.api.cost.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 项目成本累加请求 DTO（{@link com.buildcloud.project.api.cost.ProjectCostApi} 的入参）
 *
 * 为什么是**独立的 DTO** 而不是直接复用管理后台的 VO：
 * 1. VO 带前端校验注解与展示字段（如 {@code @Schema} 描述、下钻参数），RPC 契约不该跟着前端口径漂移；
 * 2. 本 DTO 多了一个 {@link #throwWhen}——**只为演示回滚而存在**，绝不能出现在对外开放的
 *    管理后台 VO 上（那会变成任何人可用的「远程让接口抛异常」开关，是安全缺陷）。
 *
 * @author buildcloud
 */
@Data
public class ProjectCostAccumulateReqDTO {

    /**
     * 项目编号（bc_project.id）
     */
    private Long projectId;

    /**
     * 成本类型，取值见 {@link com.buildcloud.project.enums.project.ProjectCostTypeEnum}
     * （1-材料成本 / 2-人工 / 3-机械 / 4-分包 / 5-其他）
     */
    private Integer costType;

    /**
     * 本次累加金额（元，正数；出库冲正时调用方传负数）
     *
     * 精度 decimal(18,2)：与 bc_contract 金额、bc_project_cost.amount 同口径。
     */
    private BigDecimal amount;

    /**
     * 业务单号（本次累加的幂等依据：material 侧的出库单号 / 申领单号）
     *
     * 参与方按它判重（见 ProjectCostServiceImpl#accumulateCost 的幂等说明），
     * 同时写进成本归集行的随附字段便于对账追源。
     */
    private String bizNo;

    /**
     * **演示用失败开关**：true 时参与方在第 1 步之后、写库之前抛异常
     *
     * ========== 它存在的唯一理由：让「AT 回滚」可演示、可测试 ==========
     * 全局回滚的验证需要一个「发起方写得对、参与方必然失败」的确定分支。
     * 若靠真实故障（如关掉 project 服务）来制造，测试就依赖外部状态、无法进 CI。
     *
     * ========== 安全边界（评审关注点，改动前必读） ==========
     * 1. 只存在于 **RPC DTO**，不对外暴露：{@code /rpc-api/**} 在基座网关与
     *    {@code SecurityConfiguration} 上都是内网端点（不经过 admin 鉴权、不被前端调用）；
     * 2. 失败只能是**业务异常**（{@code ServiceException}），不能是 Error，
     *    否则会绕过 {@code @Transactional(rollbackFor = Exception.class)} 的补偿语义；
     * 3. 生产环境不应有人传它：所有正式调用方（{@code SeataOutboundService}）传的都是
     *    业务侧入参的原值，没有任何链路会把它置 true——它是本地演示/集成测试的输入。
     *    若将来要上生产，把这个字段连同分支一起删掉即可（无其它引用面）。
     */
    private Boolean throwWhen;

}
