package com.buildcloud.material.service.requisition.mq;

import com.buildcloud.material.dal.dataobject.requisition.RequisitionDO;
import com.buildcloud.material.dal.dataobject.requisition.RequisitionItemDO;
import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import com.buildcloud.material.dal.mysql.requisition.RequisitionItemMapper;
import com.buildcloud.material.dal.mysql.requisition.RequisitionMapper;
import com.buildcloud.material.dal.mysql.stock.MaterialStockMapper;
import com.buildcloud.material.dal.mysql.stock.StockLogMapper;
import com.buildcloud.material.enums.requisition.RequisitionStatusEnum;
import com.buildcloud.material.enums.stock.StockBizTypeEnum;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * V2 申领扣减的**事务承载类**：DB 真实扣减 + 流水落库 + 状态推进
 *
 * ========== 为什么单独成类（而不是写在 {@code RequisitionDeductConsumer} 里） ==========
 *
 * 两个原因，都来自本项目踩过的坑：
 * 1. **自调用陷阱**：`@Transactional` 靠 Spring AOP 代理生效，**同类内部 this.xxx() 调用不经过代理**，
 *    事务静默失效——代码看着有注解、实际每条 SQL 自动提交，"整单原子"变成空话。
 *    把事务方法放到独立 bean、由消费者**注入代理对象**调用，从结构上消除这个隐患
 *    （单测里还会断言"第 2 行失败时第 1 行也必须回滚"，专门盯这条）。
 * 2. **可测性**：事务语义（回滚）必须在有真实事务的上下文里验证，而 MQ 的 ListenerContainer
 *    在 H2 单测里不起（也不想为它起一套 Broker）。独立 bean 让单测能直接调
 *    {@link #deduct} 验证全部幂等/回滚/兜底路径，MQ 只负责"把消息递过来"这一薄层。
 *
 * ========== 为什么影响 0 行必须抛错、而不是"优雅返回" ==========
 *
 * `available_qty >= qty` 是 spec §6.1「防超卖三道防线」的**第二道（最后一道实时防线）**。
 * 影响 0 行只有两种可能：
 * 1. 库存行不存在/已删除 → 数据事故；
 * 2. **Redis 说够、DB 不够** → 漂移已经发生（Redis 被清、回滚丢失、人工改库）。
 * 两种都必须让人知道。若静默 ACK，表现是"申领成功了、库存没扣"，账面永久少一块且无人知晓
 * ——lessons 里反复强调的"最难查的一类账不平"。
 * 所以：抛异常 → RocketMQ 按 {@code MAX_RECONSUME_TIMES} 重投 → 仍失败进死信
 * `%DLQ%buildcloud-material-requisition-deduct-consumer` → 对账 Job（P4）兜底。
 * 重投在这里不是"期待运气变好"，而是给瞬时故障（连接抖动 / 行锁等待超时）一次机会；
 * 确定性漂移一定会在死信里现身。
 *
 * ========== 为什么「已扣减(2)」也要再验一次流水（W6-P5 压测缺陷 P0 的修复） ==========
 *
 * 压测实测（[perf-report-first-round.md §4.2]）：**3390 张「已扣减(2)」单据里只有 1 张真的写了扣减流水**，
 * `bc_material_stock.available_qty` 12 分钟停在期初 1000000（version=0），Redis 已扣到 996610。
 * 同一窗口的日志里：`StockLogMapper.insert` 成功 **241** 次、`deductCas` 影响 **0 行 241** 次。
 *
 * **根因不是租户上下文**（报告 §5.2 的假设，本次已证伪）：消费线程里 `TenantContextHolder` 有值，
 * 日志里的 SQL 是 `... AND deleted = 0 AND tenant_id = 1`，参数 `1.0000, 8001, 8001, 1.0000` 全对。
 *
 * 真正的根因是本方法的**两处"静默 ACK"提前返回**：
 * <pre>
 *   [deduct][申领单不存在，丢弃消息]           → 原实现 return（= ACK）
 *   [deduct][幂等：单据已处于状态 N，跳过扣减]   → 原实现 return（= ACK）
 * </pre>
 * 后者的语义是"我已经扣过了"，但**单据状态是 2 并不等价于"本次扣减已经落库"**。
 * V2 的提交接口是「客户端超时 + 重试」的形态（压测实测 P50 2.6s / P99 8.6s，客户端 30s 超时），
 * 同一条消息被并发投递时，后到的消息看到状态 2 就 return；而**先到的那条还在事务里没提交**时，
 * 它后续的 `deductCas` 影响 0 行 → 抛错回滚 → 整笔扣减（库存 + 流水 + 状态）全被撤销。
 * 最终现场就是：状态由某条消息推到 2，但库存没减、流水 0 条，**没有任何异常留在日志里**。
 *
 * 修复口径：**幂等判据从「单据状态」改为「单据状态 + 本单本物料确有扣减流水」**。
 * 两者都成立才 ACK；缺流水就是账不平 → 抛错进死信 → 交给人/对账 Job，绝不静默通过。
 * 代价是幂等路径多一次 `COUNT(1)`（走 idx_project_biz），换的是"绝不静默漏扣"。
 *
 * @author buildcloud
 */
@Service
@Slf4j
public class RequisitionDeductTransactionService {

    @Resource
    private RequisitionMapper requisitionMapper;

    @Resource
    private RequisitionItemMapper requisitionItemMapper;

    @Resource
    private MaterialStockMapper materialStockMapper;

    @Resource
    private StockLogMapper stockLogMapper;

    /**
     * 整单扣减（**一个本地事务**：要么整单生效，要么一行都不动）
     *
     * @param message 扣减消息
     */
    @Transactional(rollbackFor = Exception.class)
    public void deduct(RequisitionDeductMessage message) {
        String reqNo = message.getReqNo();

        // ===== ① 消息自检：必须带 requisitionId 与非空明细 =====
        // 【W6-P5 缺陷修复】原来 requisitionId == null 时只打一条 WARN 就继续走行级幂等。
        // 这是压测里「3390 单只扣了 1 单」的结构性隐患之一：缺了整单闸门，幂等就只剩
        // 「读 bc_stock_log 判断本行有没有扣过」这一道，而流水表的读路由一旦与写路由不一致
        // （单表 / 分片表），行级判据就会假阴性 → 重复扣；假阳性 → 漏扣。
        // 生产侧 RequisitionDeductMessageProducer 一律带 id（见 RequisitionV2SubmitHandler），
        // 缺了它只能是消息构造出错，重投不会变好 → 抛错进死信，让人看见。
        if (message.getRequisitionId() == null) {
            throw new IllegalArgumentException("扣减消息缺少 requisitionId（整单幂等闸门无法工作）：reqNo=" + reqNo);
        }
        // 明细为空必须在**任何分支之前**拦住：否则既走不进扣减循环，又会因为幂等闸门认为
        // 「流水齐全（0 行当然齐全）」而静默 ACK —— 一条本该扣库存的消息被白白丢掉。
        // 正常消费入口 RequisitionDeductConsumer 已拦，这里属于**纵深防御**（服务可能被别处直接调用）。
        if (message.getItems() == null || message.getItems().isEmpty()) {
            throw new IllegalArgumentException("扣减消息没有明细行（无法扣减，也不能当作已处理）：reqNo=" + reqNo);
        }

        // ===== ② 整单幂等闸门：先看单据状态 =====
        RequisitionDO requisition = requisitionMapper.selectById(message.getRequisitionId());
        if (requisition == null) {
            // 【W6-P5 缺陷修复】原来是「打 error 日志 + return（ACK）」。静默 ACK 会让这条扣减消息
            // 永久消失：流水不写、库存不扣，而 Redis 预扣已经发生 → Redis 与 DB 从此分叉，
            // 且没有任何异常可供 MQ 重试或进死信。
            // 正确语义是按「消费失败」处理：抛异常 → 重投 → 仍失败进 %DLQ% → 对账 Job 兜底。
            log.error("[deduct][申领单不存在，按消费失败处理（重投/死信） reqNo={} requisitionId={}]",
                    reqNo, message.getRequisitionId());
            throw new IllegalStateException("申领单不存在，无法扣减（消息可能已过期或单据被物理删除）：reqNo="
                    + reqNo + ", requisitionId=" + message.getRequisitionId());
        }
        if (isAlreadyDeducted(requisition.getStatus())) {
            // 【W6-P5 缺陷修复：本方法是 3390 : 1 缺陷的元凶】
            // 原实现：「单据已是已扣减(2) → 直接 return（= ACK）」。
            // 但「单据状态是 2」**不等价于**「本次扣减已经落库」——压测实测有 3389 张单据
            // 状态是 2、库存却是期初值、流水 0 条（同一窗口里 StockLogMapper.insert 成功 241 次，
            // deductCas 影响 0 行 241 次）。原因链见类注释「为什么影响 0 行必须抛错」之后的
            // 「为什么『已扣减』也要再验一次流水」。
            // 区分两种情形，只对**真幂等**放行：
            //   a) 本单本物料的扣减流水都在、且流水数量与单据明细一致 → 真重复投递 → ACK（正常）；
            //   b) 缺流水 / 数量对不上 → 账不平 → 抛错进死信，绝不静默 ACK。
            verifyAlreadyDeducted(reqNo, requisition, message.getProjectId());
            return;
        }

        // ===== ③ 逐行扣减（materialId 升序，避免多行交叉加锁的 AB-BA 死锁） =====
        List<RequisitionDeductMessage.Item> items = RequisitionDeductLocalTransactionService
                .sortByMaterialId(message.getItems());
        for (RequisitionDeductMessage.Item item : items) {
            deductOneItem(reqNo, message.getProjectId(), item);
        }

        // ===== ④ 状态 CAS：已提交(1) → 已扣减(2) =====
        int rows = requisitionMapper.deductCas(requisition.getId());
        if (rows != 1) {
            // 影响 0 行 = 单据已不是已提交(1)：要么被并发消费抢先推进到 2（此时本事务里
            // 刚才的扣减必须一起回滚，否则就是重复扣减），要么被人工取消/关闭。
            // 抛出 → 整笔回滚；RocketMQ 重投时 ② 会看到状态已是 2，并**再验一次流水**才决定 ACK。
            log.error("[deduct][状态 CAS 未命中 reqNo={} status={}，回滚本次扣减]",
                    reqNo, requisition.getStatus());
            throw new IllegalStateException("申领单状态已变化，本次扣减回滚：reqNo=" + reqNo
                    + ", status=" + requisition.getStatus());
        }

        log.info("[deduct][V2 扣减完成 reqNo={} projectId={} itemCount={}]",
                reqNo, message.getProjectId(), items.size());
    }

    /**
     * 单行明细：幂等判重 → 条件扣减 → 写流水
     *
     * @param reqNo      申领单号（幂等键 / 流水 biz_no）
     * @param projectId  项目编号
     * @param item       明细（materialId + quantity，quantity 恒为正）
     */
    private void deductOneItem(String reqNo, Long projectId, RequisitionDeductMessage.Item item) {
        BigDecimal quantity = item.getQuantity();
        if (quantity == null || quantity.signum() <= 0) {
            // 数量非正的消息没有业务含义（0 扣 / 负扣都会破坏流水符号约定）
            log.error("[deductOneItem][明细数量非法，整条消息回滚 reqNo={} materialId={} qty={}]",
                    reqNo, item.getMaterialId(), quantity);
            throw new IllegalArgumentException("申领明细数量必须大于 0：reqNo=" + reqNo
                    + ", materialId=" + item.getMaterialId() + ", qty=" + quantity);
        }

        // 3.1 行级幂等：本单本物料是否已有申领扣减流水
        // 与 ② 的关系：② 是整单闸门（快），这里是行级兜底（精确到物料）。
        // 真正的价值场景：单据被人工改回 1（数据修复）后消息重投，行级判据能防止重复扣。
        Long existing = stockLogMapper.selectCountByBizNoAndType(projectId, item.getMaterialId(), reqNo,
                StockBizTypeEnum.REQUISITION_OUT.getBizType());
        if (existing != null && existing > 0) {
            MaterialStockDO stock = materialStockMapper.selectByProjectIdAndMaterialId(projectId, item.getMaterialId());
            log.warn("[deductOneItem][幂等：本行已有 {} 条扣减流水，跳过 reqNo={} materialId={} 当前DB可用量={}]",
                    existing, reqNo, item.getMaterialId(),
                    stock == null ? null : stock.getAvailableQty());
            return;
        }

        // 3.2 DB 条件扣减（防超卖第二道防线）
        int rows = materialStockMapper.reduceAvailableQtyByBusinessKey(projectId, item.getMaterialId(), quantity);
        if (rows != 1) {
            // 见类注释「为什么影响 0 行必须抛错」：这是 Redis 与 DB 漂移的唯一可观测点
            log.error("[deductOneItem][DB 兜底防线触发：Redis 预扣成功但 DB 可用量不足 reqNo={} projectId={} materialId={} qty={}]",
                    reqNo, projectId, item.getMaterialId(), quantity);
            throw new IllegalStateException(String.format(
                    "DB 条件扣减影响 0 行（Redis 与 DB 漂移）：reqNo=%s projectId=%s materialId=%s qty=%s",
                    reqNo, projectId, item.getMaterialId(), quantity));
        }

        // 3.3 写流水：quantity 取负、balance_after = 扣减后余额
        // balance_after 用「条件更新成功后重读」而不是「读+算」：
        // 并发扣减下"读到的值 - qty"可能被别人插队改掉，重读库才是这条流水真正对应的余额。
        MaterialStockDO after = materialStockMapper.selectByProjectIdAndMaterialId(projectId, item.getMaterialId());
        BigDecimal balanceAfter = after == null ? BigDecimal.ZERO : after.getAvailableQty();
        stockLogMapper.insert(RequisitionDeductLocalTransactionService.buildDeductLog(
                reqNo, projectId, item.getMaterialId(), quantity, balanceAfter));

        log.debug("[deductOneItem][扣减成功 reqNo={} materialId={} qty={} balanceAfter={}]",
                reqNo, item.getMaterialId(), quantity, balanceAfter);
    }

    /**
     * 「单据已是已扣减(2)」时的**账平校验**：流水必须齐全，且流水数量必须与单据明细一致
     *
     * ========== 为什么不能只看「有没有流水」 ==========
     * 压测缺陷修复的第一版只断言了「本单本物料至少有 1 条扣减流水」。评审时发现这还有个缺口：
     * <pre>
     *   单据明细申领 30，流水只有 -1（另一次错误消费只扣了 1），状态却是 2 ——
     *   「有流水」成立，这单会被当成幂等 ACK 掉，30 里的 29 永久少扣、无人知晓。
     * </pre>
     * 所以判据升级为**数量级一致**：
     * <pre>
     *   Σ|流水 quantity|（本单本物料、biz_type=2）== 单据明细 bc_requisition_item.quantity 合计
     * </pre>
     * 与性能压测的验收断言（「单据数 == 流水数 == 库存扣减量」）同口径——
     * 压测里要断言的东西，运行时也应该守。
     *
     * ========== 为什么用「单据明细」而不是「消息明细」 ==========
     * 消息可能与单据不一致（旧消息重投、消息被篡改）。对账口径的权威是**库里的单据**
     * （Redis 预扣量也是按单据算的），所以以 `bc_requisition_item` 为准。
     * 顺带这也替掉了「消息 items 可能为 null」的隐患。
     *
     * @param reqNo       申领单号
     * @param requisition 单据（状态已是已扣减及之后）
     * @param projectId   项目编号（分片键 / 流水检索键）
     */
    private void verifyAlreadyDeducted(String reqNo, RequisitionDO requisition, Long projectId) {
        List<RequisitionItemDO> requisitionItems = requisitionItemMapper
                .selectListByRequisitionId(requisition.getId());
        if (requisitionItems.isEmpty()) {
            // 没有明细却已是已扣减：单据数据本身不完整，不能当幂等处理
            log.error("[deduct][账不平：单据已处于状态 {} 但没有任何明细行 reqNo={} requisitionId={}]",
                    requisition.getStatus(), reqNo, requisition.getId());
            throw new IllegalStateException("单据已是已扣减(2) 但没有任何明细行（账不平）：reqNo=" + reqNo
                    + ", requisitionId=" + requisition.getId());
        }
        for (RequisitionItemDO item : requisitionItems) {
            Long itemMaterialId = item.getMaterialId();
            BigDecimal itemQuantity = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
            // 本单本物料已落库的扣减流水条数 + 扣减量合计（一次查询取两者，避免 N 次往返）
            BigDecimal deducted = stockLogMapper.selectAbsSumByBizNoAndType(projectId, itemMaterialId, reqNo,
                    StockBizTypeEnum.REQUISITION_OUT.getBizType());
            if (deducted == null) {
                log.error("[deduct][账不平：单据已处于状态 {} 但本行没有扣减流水，"
                                + "按消费失败处理（重投/死信 + 对账 Job 兜底） reqNo={} materialId={}]",
                        requisition.getStatus(), reqNo, itemMaterialId);
                throw new IllegalStateException("单据已是已扣减(2) 但缺少扣减流水（账不平）：reqNo=" + reqNo
                        + ", materialId=" + itemMaterialId + ", status=" + requisition.getStatus());
            }
            if (deducted.compareTo(itemQuantity.abs()) != 0) {
                log.error("[deduct][账不平：单据已处于状态 {} 但流水合计 {} ≠ 明细数量 {}，"
                                + "按消费失败处理（重投/死信 + 对账 Job 兜底） reqNo={} materialId={}]",
                        requisition.getStatus(), deducted, itemQuantity, reqNo, itemMaterialId);
                throw new IllegalStateException("单据已是已扣减(2) 但扣减流水与明细数量不一致（账不平）：reqNo="
                        + reqNo + ", materialId=" + itemMaterialId
                        + ", 流水合计=" + deducted + ", 明细数量=" + itemQuantity);
            }
        }
        log.info("[deduct][幂等：单据已处于状态 {} 且扣减流水齐全、数量一致，跳过扣减 reqNo={} itemCount={}]",
                requisition.getStatus(), reqNo, requisitionItems.size());
    }

    /**
     * 判断单据是否已扣减（或更靠后的状态）——整单幂等判据
     *
     * 只把「已扣减(2) 及之后」视为已处理；草稿(0)/已提交(1) 都要继续处理。
     * 已关闭(8)/已取消(9) **不算**已处理，会继续走扣减逻辑，最终被 DB 条件更新或状态 CAS 拦住 →
     * 抛错进重试/死信，由对账 Job（P4）兜底。**不在这里静默 ACK**：终态单据收到扣减消息
     * 说明 P3 的回滚与消息投递发生了竞态，属于必须让人看见的异常。
     *
     * @param status 单据状态
     * @return 是否已扣减
     */
    private boolean isAlreadyDeducted(Integer status) {
        if (status == null) {
            return false;
        }
        return RequisitionStatusEnum.DEDUCTED.getStatus().equals(status)
                || RequisitionStatusEnum.OUTBOUND.getStatus().equals(status)
                || RequisitionStatusEnum.COMPLETED.getStatus().equals(status)
                || RequisitionStatusEnum.PARTIAL_RETURNED.getStatus().equals(status);
    }

}
