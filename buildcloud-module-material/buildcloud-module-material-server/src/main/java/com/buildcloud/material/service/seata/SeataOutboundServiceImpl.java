package com.buildcloud.material.service.seata;

import cn.hutool.core.collection.CollUtil;
import cn.iocoder.yudao.framework.common.exception.ErrorCode;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import com.buildcloud.material.dal.dataobject.stock.StockLogDO;
import com.buildcloud.material.dal.mysql.stock.SeataStockMapper;
import com.buildcloud.material.dal.mysql.stock.StockLogMapper;
import com.buildcloud.material.enums.stock.StockBizTypeEnum;
import com.buildcloud.project.api.cost.ProjectCostApi;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.seata.spring.annotation.GlobalTransactional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static com.buildcloud.material.enums.ErrorCodeConstants.OUTBOUND_COST_ACCUMULATE_FAILED;
import static com.buildcloud.material.enums.ErrorCodeConstants.REQUISITION_OUTBOUND_ITEM_EMPTY;
import static com.buildcloud.material.enums.ErrorCodeConstants.REQUISITION_RETURN_COST_FAILED;
import static com.buildcloud.material.enums.ErrorCodeConstants.STOCK_NOT_ENOUGH;
import static com.buildcloud.material.enums.ErrorCodeConstants.STOCK_NOT_EXISTS;

/**
 * {@link SeataOutboundService} 的实现（**Seata AT 全局事务发起方**）
 *
 * ========== 一、代码结构为什么长这样（先说结论：几乎没有"分布式"代码） ==========
 * 整个跨服务一致性只靠**一个注解 + 一次 Feign 调用**：
 * <pre>
 *   @GlobalTransactional        ← Seata 在方法入口向 TC 申请 XID
 *   @Transactional              ← 本地事务（库存 + 流水 + undo_log 同一本地事务提交）
 *   reduceAvailableQty(...)     ← 本地 SQL，被 Seata 代理，产生 branch + undo_log
 *   projectCostApi.accumulate() ← Feign，XID 由 Seata 的 HTTP 拦截器放进请求头 TX_XID
 *   抛异常                       ← 两段回滚：本地事务 + TC 通知所有分支按 undo_log 补偿
 * </pre>
 * 三处**必须对**，任何一处漏了都会退化成"看起来用了分布式事务，实际没有"：
 * <ol>
 *   <li>{@code @GlobalTransactional} 加在**被 Spring 代理的 @Service** 上（Seata 2.6 不增强 @Bean 方法）；</li>
 *   <li>数据源必须被 Seata 代理（{@code spring.datasource.dynamic.seata: true} + 该数据源 {@code seata: true}），
 *       否则本地 SQL 不会产生 undo_log，"回滚"时 TC 发现没有分支可回滚——**静默成功**，最危险；</li>
 *   <li>发起方必须能传 XID（Seata 自带 HTTP 拦截器 + {@code seata.client.http.interceptor-enabled}），
 *       参与方必须能接（默认开启）。XID 传丢的表现是：project 侧起了一个**独立**本地事务并提交，
 *       material 回滚时它已经落地 → 成本多算，且 project 日志里看不出任何异常。</li>
 * </ol>
 *
 * ========== 二、失败语义与顺序（L3-18 的正面应用） ==========
 * 本方法内有**两类写资源**：本地 DB（事务内，可回滚）与远端服务（全局事务内，可补偿）。
 * 顺序选的是「**先本地、后远端**」，理由是失败时的中断态可被 Seata 覆盖：
 * <pre>
 * 本地成功 → 远端失败  ：本地事务回滚（DB 回到原样）+ TC 回滚远端（远端本就没提交成功）
 *                       → 中断态为零，这是一条干净的失败路径
 * 远端成功 → 本地失败  ：本地事务回滚 + TC 通知远端按 undo_log 补偿
 *                       （也能一致，但中间态存在时间更长，全局锁持有更久）
 * </pre>
 * 两种顺序 AT 都保证一致性，选前者是因为**失败更快、全局锁持有更短**：
 * 库存不足这种最常见失败（`available_qty >= quantity` 影响 0 行）在第一步就中断，
 * 根本不会走到 RPC，也就不会占用 project 侧任何资源。
 *
 * ========== 三、为什么要显式检查 CommonResult ==========
 * 基座 Feign 返回的是 {@code CommonResult<T>}。project 侧抛业务异常时，
 * 经过基座全局异常处理器后**HTTP 状态码仍是 200**，body 里是 {@code code != 0}。
 * 若这里只判 `result != null` 就当成功，失败会被当成成功提交全局事务——
 * 这正是 lessons L3-10（"HTTP 200 + JSON body code=401"）的同款陷阱，
 * 只不过这次发生在本项目自己的 RPC 之间。**必须判 code**。
 *
 * ========== 四、成本金额口径（一个诚实的取舍） ==========
 * 金额 = Σ(出库数量 × 物料单价)。但当前 `bc_material` / `bc_material_stock` **都没有价格字段**
 * （W2 建表时物料域只做了主数据与数量），本 Phase 也不在本任务范围内加价格主数据——
 * 那属于合同/成本域的字段扩展（AGENTS R-4：改数据库结构需先确认）。
 * 因此单价由**调用方传入**（{@code unitPrices}）：
 * - 生产调用方应从合同清单价/物料价格主数据取（W7 合同结算落地时接上）；
 * - 缺价时按 0 计并打 WARN，**绝不静默**：0 元成本会让"库存减了、成本没动"看起来像正常提交，
 *   而这恰恰是本 Phase 要避免的那类不一致。
 *
 * @author buildcloud
 */
@Service
@Validated
@Slf4j
public class SeataOutboundServiceImpl implements SeataOutboundService {

    /**
     * 出库单号前缀（与入库的 IN- 区分，便于在流水里一眼挑出）
     */
    private static final String OUT_BIZ_NO_PREFIX = "OUT-";

    @Resource
    private SeataStockMapper seataStockMapper;

    @Resource
    private StockLogMapper stockLogMapper;

    /**
     * project 服务的成本归集 RPC（Feign）
     *
     * 注入**接口**而不是具体实现：集成测试可以直接 {@code @MockBean} 它来模拟参与方失败，
     * 不需要启动 project 服务；同时它也是"跨服务边界"在代码上的唯一体现。
     */
    @Resource
    private ProjectCostApi projectCostApi;

    // ========== 出库 + 成本累加 ==========

    @Override
    @GlobalTransactional(name = "buildcloud-outbound-accumulate-cost", rollbackFor = Exception.class)
    @Transactional(rollbackFor = Exception.class)
    public SeataOutboundResult outboundAndAccumulateCost(Long requisitionId, Long projectId,
                                                         Map<Long, BigDecimal> items,
                                                         Map<Long, BigDecimal> unitPrices,
                                                         boolean throwWhen) {
        // 1. 参数与业务前置校验（空明细不产生全局事务——见 ErrorCodeConstants.REQUISITION_OUTBOUND_ITEM_EMPTY）
        validateItems(requisitionId, projectId, items);
        String bizNo = buildBizNo(requisitionId);

        // 2. 本地：逐行扣库存 + 写扣减流水（同一本地事务）
        //    按 materialId 升序处理：与 W4 的加锁顺序约定一致（防死锁的唯一约定，
        //    见 RequisitionApprovalServiceImpl 类注释"四类写动作的加锁顺序"）
        List<SeataOutboundResult.StockSnapshot> snapshots = new ArrayList<>(items.size());
        for (Map.Entry<Long, BigDecimal> entry : sortedEntries(items)) {
            Long materialId = entry.getKey();
            BigDecimal quantity = entry.getValue();
            snapshots.add(reduceStock(projectId, materialId, quantity, bizNo));
        }

        // 3. 计算本次的材料成本金额（Σ 数量 × 单价），缺价按 0 并 WARN
        BigDecimal amount = computeAmount(projectId, items, unitPrices, bizNo);

        // 4. 跨服务：回写项目成本（Feign，XID 由 Seata 拦截器透传）
        //    这一步在**本地事务未提交**时发生，所以本地 SQL 已经执行但未提交；
        //    若远端失败抛异常，本地事务回滚 → 库存回到出库前（集成测试断言的就是这个数）
        accumulateCostOnProject(projectId, amount, bizNo, throwWhen, OUTBOUND_COST_ACCUMULATE_FAILED);

        // 5. 组装结果（globalCommit = true 只在这里出现：能走到这一步说明两个服务都没抛异常，
        //    方法正常返回后由 Seata 的 TransactionalTemplate 提交；见类注释第四节的诚实说明——
        //    提交失败会在方法外抛异常，不会返回 false 的假成功）
        log.info("[outboundAndAccumulateCost][出库 + 成本归集完成 requisitionId={} projectId={} amount={} items={} throwWhen={}]",
                requisitionId, projectId, amount, items.size(), throwWhen);
        return SeataOutboundResult.builder()
                .requisitionId(requisitionId)
                .projectId(projectId)
                .amount(amount)
                .availableAfter(snapshots)
                .globalCommit(Boolean.TRUE)
                .build();
    }

    // ========== 退料 + 成本冲回 ==========

    @Override
    @GlobalTransactional(name = "buildcloud-return-reverse-cost", rollbackFor = Exception.class)
    @Transactional(rollbackFor = Exception.class)
    public SeataOutboundResult returnAndReverseCost(Long requisitionId, Long projectId,
                                                    Map<Long, BigDecimal> items,
                                                    Map<Long, BigDecimal> unitPrices,
                                                    boolean throwWhen) {
        validateItems(requisitionId, projectId, items);
        String bizNo = buildBizNo(requisitionId);

        // 1. 本地：逐行回库 + 写退回流水（biz_type=3，quantity 记正数）
        //    与出库对称，仍按 materialId 升序加锁
        List<SeataOutboundResult.StockSnapshot> snapshots = new ArrayList<>(items.size());
        for (Map.Entry<Long, BigDecimal> entry : sortedEntries(items)) {
            snapshots.add(increaseStock(projectId, entry.getKey(), entry.getValue(), bizNo));
        }

        // 2. 成本冲回：金额取负（amount = amount + (-x)）。
        //    显式取负而不是让调用方传负数数量：见 SeataOutboundService#returnAndReverseCost 的注释。
        BigDecimal amount = computeAmount(projectId, items, unitPrices, bizNo).negate();

        // 3. 跨服务回冲
        reverseCostOnProject(projectId, amount, bizNo, throwWhen);

        log.info("[returnAndReverseCost][退料 + 成本冲回完成 requisitionId={} projectId={} amount={} items={}]",
                requisitionId, projectId, amount, items.size());
        return SeataOutboundResult.builder()
                .requisitionId(requisitionId)
                .projectId(projectId)
                .amount(amount)
                .availableAfter(snapshots)
                .globalCommit(Boolean.TRUE)
                .build();
    }

    // ========== 本地库存动作 ==========

    /**
     * 单行出库扣减 + 写扣减流水（**同一本地事务**）
     *
     * @param projectId  项目编号
     * @param materialId 物料编号
     * @param quantity   出库数量（> 0）
     * @param bizNo      业务单号
     * @return 出库后快照
     */
    private SeataOutboundResult.StockSnapshot reduceStock(Long projectId, Long materialId,
                                                          BigDecimal quantity, String bizNo) {
        // 1. 条件更新：`available_qty >= quantity` 是防超卖的最后防线（spec §6.1 步骤④同款语义）
        int updated = seataStockMapper.reduceAvailableQtyForOutbound(projectId, materialId, quantity);
        if (updated != 1) {
            // 0 行有两种含义，用一次查询区分：库存行不存在 vs 余额不足。
            // 为什么要区分：前者是配置/数据问题（应告警），后者是正常业务拒绝（用户可感知），
            // 混成一个错误码会让告警把正常的"库存不足"也当事故报出来。
            MaterialStockDO stock = seataStockMapper.selectByProjectAndMaterialForOutbound(projectId, materialId);
            if (stock == null) {
                throw exception(STOCK_NOT_EXISTS);
            }
            throw exception(STOCK_NOT_ENOUGH, stock.getAvailableQty(), quantity);
        }

        // 2. 读回出库后的可用量（用于返回值与断言）
        //    为什么允许"再查一次"而不是用 `出库前 - quantity` 推算：条件更新可能被别人插队，
        //    读回库里的真实值才是 L3-10 的口径（断言返回值 == 库值）。
        MaterialStockDO stock = seataStockMapper.selectByProjectAndMaterialForOutbound(projectId, materialId);
        BigDecimal availableAfter = stock == null ? BigDecimal.ZERO : stock.getAvailableQty();

        // 3. 写流水：biz_type=2 申领扣减，quantity 记**负数**（与 StockBizTypeEnum 的符号约定一致）
        stockLogMapper.insert(StockLogDO.builder()
                .projectId(projectId)
                .materialId(materialId)
                .bizType(StockBizTypeEnum.REQUISITION_OUT.getBizType())
                .bizNo(bizNo)
                .quantity(quantity.negate())
                .balanceAfter(availableAfter)
                .remark("Seata 出库：申领单 " + bizNo)
                .build());

        return SeataOutboundResult.StockSnapshot.builder()
                .materialId(materialId)
                .quantity(quantity)
                .availableQty(availableAfter)
                .build();
    }

    /**
     * 单行回库 + 写退回流水（退料/冲正，**同一本地事务**）
     *
     * @param projectId  项目编号
     * @param materialId 物料编号
     * @param quantity   回库数量（> 0）
     * @param bizNo      业务单号
     * @return 回库后快照
     */
    private SeataOutboundResult.StockSnapshot increaseStock(Long projectId, Long materialId,
                                                            BigDecimal quantity, String bizNo) {
        int updated = seataStockMapper.increaseAvailableQtyForOutbound(projectId, materialId, quantity);
        if (updated != 1) {
            // 只增不减，影响 0 行只可能是"库存行不存在/已删除"——这是数据问题，直接抛
            throw exception(STOCK_NOT_EXISTS);
        }
        MaterialStockDO stock = seataStockMapper.selectByProjectAndMaterialForOutbound(projectId, materialId);
        BigDecimal availableAfter = stock == null ? BigDecimal.ZERO : stock.getAvailableQty();
        // 退回流水 quantity 记正数（StockBizTypeEnum 约定）
        stockLogMapper.insert(StockLogDO.builder()
                .projectId(projectId)
                .materialId(materialId)
                .bizType(StockBizTypeEnum.RETURN.getBizType())
                .bizNo(bizNo)
                .quantity(quantity)
                .balanceAfter(availableAfter)
                .remark("Seata 退料：申领单 " + bizNo)
                .build());
        return SeataOutboundResult.StockSnapshot.builder()
                .materialId(materialId)
                .quantity(quantity)
                .availableQty(availableAfter)
                .build();
    }

    // ========== 跨服务调用 ==========

    /**
     * 调用 project 服务的成本累加（并**正确解释** CommonResult）
     *
     * ========== 两种失败的传播方式是不同的，这里都覆盖（评审重点） ==========
     * <table>
     *   <tr><th>参与方失败形态</th><th>发起方观察到什么</th><th>怎么处理</th></tr>
     *   <tr>
     *     <td>返回 {@code CommonResult} 且 {@code code != 0}</td>
     *     <td>正常返回，可读 code/msg</td>
     *     <td>判 code → 抛 {@code errorCode}（业务错误码，带双方信息）</td>
     *   </tr>
     *   <tr>
     *     <td>抛异常 / 超时 / 连接失败（Feign 层异常）</td>
     *     <td>{@code FeignException} 或 {@code RetryableException} 直接冒出来</td>
     *     <td>**不吞、不改类型**：让它原样抛出去</td>
     *   </tr>
     * </table>
     *
     * 第二行为什么"不包装成业务错误码"（这条是评审后改的，第一版写错了）：
     * 全局回滚依赖**异常从方法体里抛出去**，任何 Throwable 都能触发
     * {@code @GlobalTransactional(rollbackFor = Exception.class)} 与
     * {@code @Transactional(rollbackFor = Exception.class)} 的回滚，因此包装与否不影响回滚。
     * 但包装会**丢掉真实原因**（{@code FeignException: status 503} → 变成一句
     * "项目成本归集失败（项目 x，金额 y）：xxx"），排障时要多翻一层；
     * 而 Feign 异常本身带 status、请求 URL 与响应体，是最有价值的现场。
     * 所以：**能在返回值里读到的失败，翻译成业务错误码；读不到的失败，原样上抛。**
     *
     * @param projectId   项目编号
     * @param amount      增量金额
     * @param bizNo       业务单号
     * @param throwWhen   是否让参与方故意失败（演示）
     * @param errorCode   失败时抛出的错误码（出库 / 退料用不同的码，见 ErrorCodeConstants）
     */
    private void accumulateCostOnProject(Long projectId, BigDecimal amount, String bizNo,
                                         boolean throwWhen,
                                         ErrorCode errorCode) {
        ProjectCostAccumulateReqDTO reqDTO = SeataOutboundService.buildCostRequest(
                projectId, amount, bizNo, throwWhen);
        CommonResult<BigDecimal> result = projectCostApi.accumulateCost(reqDTO);
        // 必须判 code：HTTP 200 + code != 0 是基座 RPC 的失败表达（类注释第三节）
        if (result == null) {
            throw exception(errorCode, projectId, amount, "project 服务返回空响应");
        }
        if (!CommonResult.isSuccess(result.getCode())) {
            throw exception(errorCode, projectId, amount,
                    String.format("code=%s, msg=%s", result.getCode(), result.getMsg()));
        }
        log.info("[accumulateCostOnProject][成本累加成功 projectId={} delta={} 累计={} bizNo={}]",
                projectId, amount, result.getData(), bizNo);
    }

    /**
     * 调用 project 服务的成本冲回（负数累加）
     *
     * 失败语义与 {@link #accumulateCostOnProject} 完全一致（含"Feign 异常原样上抛"那条约定），
     * 只是错误码不同：成本没加上 vs 成本没减掉，处置动作不同，告警要能区分。
     *
     * @param projectId 项目编号
     * @param amount    负数金额
     * @param bizNo     业务单号
     * @param throwWhen 演示用失败开关
     */
    private void reverseCostOnProject(Long projectId, BigDecimal amount, String bizNo, boolean throwWhen) {
        ProjectCostAccumulateReqDTO reqDTO = SeataOutboundService.buildCostRequest(
                projectId, amount, bizNo, throwWhen);
        CommonResult<BigDecimal> result = projectCostApi.accumulateCost(reqDTO);
        if (result == null || !CommonResult.isSuccess(result.getCode())) {
            throw exception(REQUISITION_RETURN_COST_FAILED, projectId, amount,
                    result == null ? "project 服务返回空响应"
                            : String.format("code=%s, msg=%s", result.getCode(), result.getMsg()));
        }
        log.info("[reverseCostOnProject][成本冲回成功 projectId={} delta={} 累计={} bizNo={}]",
                projectId, amount, result.getData(), bizNo);
    }

    // ========== 纯计算与小工具 ==========

    /**
     * 计算材料成本金额：Σ(数量 × 单价)，保留 2 位小数（银行家舍入，与金额口径一致）
     *
     * 缺价（unitPrices 里没有该物料，或值为 null）时按 0 计并打 WARN——
     * 不静默是刻意的：0 元成本会造成"库存减了、成本没动"的错觉（见类注释第四节）。
     *
     * @param projectId  项目编号
     * @param items      明细
     * @param unitPrices 单价
     * @param bizNo      业务单号（日志用）
     * @return 金额（元，非负）
     */
    BigDecimal computeAmount(Long projectId, Map<Long, BigDecimal> items,
                             Map<Long, BigDecimal> unitPrices, String bizNo) {
        BigDecimal total = BigDecimal.ZERO;
        for (Map.Entry<Long, BigDecimal> entry : sortedEntries(items)) {
            BigDecimal price = unitPrices == null ? null : unitPrices.get(entry.getKey());
            if (price == null) {
                log.warn("[computeAmount][物料缺单价，按 0 计成本 projectId={} materialId={} bizNo={}]",
                        projectId, entry.getKey(), bizNo);
                continue;
            }
            total = total.add(price.multiply(entry.getValue()));
        }
        return total.setScale(2, RoundingMode.HALF_EVEN);
    }

    /**
     * 明细参数校验：空明细/非正数量直接拒绝（不产生全局事务）
     *
     * @param requisitionId 申领单编号
     * @param projectId     项目编号
     * @param items         明细
     */
    private void validateItems(Long requisitionId, Long projectId, Map<Long, BigDecimal> items) {
        if (projectId == null || CollUtil.isEmpty(items)) {
            throw exception(REQUISITION_OUTBOUND_ITEM_EMPTY, requisitionId);
        }
        for (Map.Entry<Long, BigDecimal> entry : items.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue().signum() <= 0) {
                // 数量必须为正：负数会穿过 `available_qty >= quantity` 把回库写成扣库
                throw exception(REQUISITION_OUTBOUND_ITEM_EMPTY, requisitionId);
            }
        }
    }

    /**
     * 按 materialId 升序排列明细项（**防死锁的唯一约定**，与 W4 一致）
     *
     * @param items 明细
     * @return 排序后的 entry 列表
     */
    private List<Map.Entry<Long, BigDecimal>> sortedEntries(Map<Long, BigDecimal> items) {
        List<Map.Entry<Long, BigDecimal>> entries = new ArrayList<>(items.entrySet());
        entries.sort(Comparator.comparing(Map.Entry::getKey));
        return entries;
    }

    /**
     * 生成出库/退料业务单号：OUT-{申领单号}
     *
     * 为什么用申领单号而不是随机号：成本归集侧用它追源（{@code bizNo} 一路传到 project 的日志），
     * 用申领单号可以直接和审批/申领单对上；同一张单出库与退料共用前缀空间也没问题——
     * 流水表的区分靠 biz_type（2 扣减 / 3 退回），不靠单号。
     *
     * @param requisitionId 申领单编号
     * @return 业务单号
     */
    private String buildBizNo(Long requisitionId) {
        return OUT_BIZ_NO_PREFIX + requisitionId;
    }

}
