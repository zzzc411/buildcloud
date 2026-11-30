package com.buildcloud.project.service.cost;

import cn.hutool.core.util.ObjectUtil;
import com.buildcloud.project.api.cost.dto.ProjectCostAccumulateReqDTO;
import com.buildcloud.project.dal.mysql.project.ProjectCostMapper;
import com.buildcloud.project.enums.project.ProjectCostTypeEnum;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static com.buildcloud.project.enums.ErrorCodeConstants.PROJECT_COST_AMOUNT_ZERO;
import static com.buildcloud.project.enums.ErrorCodeConstants.PROJECT_COST_DEMO_THROW;
import static com.buildcloud.project.enums.ErrorCodeConstants.PROJECT_COST_PARAM_INVALID;

/**
 * 项目成本归集 Service 实现（Seata AT 参与方，plan-w6 Phase 1）
 *
 * ========== 一、这个类为什么短得可疑（以及为什么短才是对的） ==========
 * 全局事务的参与方**不需要写补偿逻辑**。AT 模式把「补偿」下沉到了框架：
 * 一阶段结束时 Seata 自动记录「这一行改前是什么、改后是什么」（前/后镜像）写进 undo_log，
 * 发起方失败时 TC 让本服务按前镜像反向补偿。参与方的代码与「没有分布式事务」时**完全一样**：
 * 本地事务 + 业务 SQL + 抛异常即失败。
 *
 * 对比一下同一件事的另两种写法，就能看出收益在哪：
 * <pre>
 * TCC        ：要额外写 try/confirm/cancel 三个方法，cancel 必须自己保证幂等与空回滚
 * 本地消息表 ：要在本地事务里再插一张消息表 + 定时投递 + 消费端幂等，一致性是"最终"的
 * AT（本类） ：local transaction 即可 —— 代价是全局锁（见下）
 * </pre>
 *
 * ========== 二、幂等：为什么本方法**不做**幂等判重（以及谁该做） ==========
 * 表面看「累加金额」是最怕重复的操作：同一笔出库被累加两次，项目成本就虚高。
 * 但重复从哪来？只有两个来源：
 * 1. **发起方重试**（Feign 超时重发）：本方法在全局事务内，重试会带着同一个 XID/branch，
 *    TC 的分支注册是幂等的，Seata 也不会把同一分支执行两次；
 * 2. **上游业务重复触发**（同一张申领单出库两次）：那是 material 侧状态机 CAS 的职责
 *    （{@code outboundCas} 的 {@code WHERE status = 已扣减} 只允许一次出库），
 *    在这里再判一遍就是**把幂等责任放到了错误的层**——本服务没有申领单状态，
 *    只能靠 {@code bizNo} 猜，而猜错的后果是"该加的钱没加"（比多加更难发现）。
 *
 * 结论：**幂等由发起方的状态机保证，参与方只做本地原子累加**。
 * {@code bizNo} 仅用于日志排障（哪个业务单引起的这笔成本），不参与判重。
 * （若将来出现"跨全局事务重放同一 bizNo"的真实需求——例如 material 侧改用本地消息表兜底——
 *  那时才需要一张成本流水表做唯一键判重；当前 Seata 链路不需要，多写一层反而是死代码。）
 *
 * ========== 三、事务与注解 ==========
 * {@code @Transactional(rollbackFor = Exception.class)}：本地事务边界。
 * 本方法**没有** {@code @GlobalTransactional}——它是参与方，不是发起方。
 * 若误加，会变成"本地新开一个全局事务"，与发起方的 XID 割裂，
 * 表现为：发起方回滚了，本服务的写入却提交了（**最容易犯、最难查的 AT 误用**）。
 *
 * @author buildcloud
 */
@Service
@Validated
@Slf4j
public class ProjectCostServiceImpl implements ProjectCostService {

    @Resource
    private ProjectCostMapper projectCostMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal accumulateCost(ProjectCostAccumulateReqDTO reqDTO) {
        // 1. 参数校验：用业务错误码（见 ErrorCodeConstants 的说明），而非 IllegalArgumentException
        validateParam(reqDTO);

        // 2. 断言事务上下文（不阻断业务，只留痕）：这里应当存在一个"被 Seata 管理的本地事务"。
        //    正常情形由 @Transactional 保证；若将来有人把本方法从 RPC 入口挪到别处、
        //    或被 @Transactional(propagation = NOT_SUPPORTED) 包住，日志会先在排障时给出线索。
        log.info("[accumulateCost][参与全局事务 projectId={} costType={} amount={} bizNo={} throwWhen={}]",
                reqDTO.getProjectId(), reqDTO.getCostType(), reqDTO.getAmount(),
                reqDTO.getBizNo(), reqDTO.getThrowWhen());

        // 3. **演示用失败分支**：校验通过、**写库之前**抛业务异常。
        //    为什么放在写库之前：失败点必须落在"参与方没有产生任何本地写入"的位置，
        //    这样验证的才是「发起方（已扣库存）被回滚」；若放在写库之后，
        //    参与方本地事务自己就会回滚，验证不到 AT 二阶段对**发起方**的补偿。
        //    （两种回滚都值得测，但任务书要的是后者——见 SeataOutboundService 的用例设计。）
        if (Boolean.TRUE.equals(reqDTO.getThrowWhen())) {
            throw exception(PROJECT_COST_DEMO_THROW, reqDTO.getProjectId(), reqDTO.getAmount());
        }

        // 4. 原子累加：优先 UPDATE（绝大多数情形已有归集行），影响 0 行才走"插或加"的一条语句。
        //    为什么不在 UPSERT 之外再写"先查再判"：那是读-改-写，并发下丢失更新（见 Mapper 注释）。
        int updatedRows = projectCostMapper.accumulateAmount(reqDTO.getProjectId(),
                reqDTO.getCostType(), reqDTO.getAmount());
        if (updatedRows == 0) {
            // 首笔归集（或该行被逻辑删除）：INSERT ... ON DUPLICATE KEY UPDATE 由唯一键决定分支，
            // 并发首插不会撞 uk_project_cost 报错，也不会把金额加两遍。
            projectCostMapper.insertOrAccumulate(reqDTO.getProjectId(),
                    reqDTO.getCostType(), reqDTO.getAmount());
        }

        // 5. 回查累计金额作为返回值（L3-10 口径：返回值必须等于库里的值，不能拿"应用层推算值"糊弄）
        BigDecimal amount = projectCostMapper.selectAmount(reqDTO.getProjectId(), reqDTO.getCostType());
        log.info("[accumulateCost][归集完成 projectId={} costType={} delta={} 累计={}]",
                reqDTO.getProjectId(), reqDTO.getCostType(), reqDTO.getAmount(), amount);
        return amount == null ? BigDecimal.ZERO : amount;
    }

    /**
     * 参数校验（项目非空、成本类型合法、金额非 0）
     *
     * 校验失败抛业务错误码：经 Feign 回到发起方时是解得出 code 的 {@code CommonResult}，
     * 发起方日志能直接读到「成本归集参数不正确（项目 [x]，成本类型 [y]）」，而不是一段 500。
     *
     * @param reqDTO 请求
     */
    private void validateParam(ProjectCostAccumulateReqDTO reqDTO) {
        // 入参本身为 null 时也按业务错误码拒绝（Feign 传空 body 会走到这里）
        if (reqDTO == null || reqDTO.getProjectId() == null
                || !ProjectCostTypeEnum.isValid(reqDTO.getCostType())) {
            throw exception(PROJECT_COST_PARAM_INVALID,
                    reqDTO == null ? null : reqDTO.getProjectId(),
                    reqDTO == null ? null : reqDTO.getCostType());
        }
        // 金额 0 没有业务意义，且会凭空建出一行 0 元归集（见 ErrorCodeConstants）
        if (ObjectUtil.isNull(reqDTO.getAmount()) || reqDTO.getAmount().signum() == 0) {
            throw exception(PROJECT_COST_AMOUNT_ZERO);
        }
    }

}
