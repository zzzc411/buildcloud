package com.buildcloud.material.dal.mysql.stock;

import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

/**
 * 项目库存 Mapper（**W6-P1 扩展：Seata AT 出库/回库专用**）
 *
 * ========== 为什么另起一个 Mapper，而不是往 {@link MaterialStockMapper} 里加方法 ==========
 * 三个理由，前两个是硬约束：
 *
 * 1. **并行写者隔离**：{@code MaterialStockMapper} 是 W4-P3/P4 与 W5-P1/P2/P3/P4 的公共文件，
 *    W6 期间还有 `w5p5-guard` 等 worker 在同一工作区改 material 的 service/config。
 *    往公共 Mapper 里追加方法会让两边的 diff 撞在一起（L3-17：共享工作区下的写冲突）。
 *    新文件无争议，评审时也能一眼看清"这是 W6-P1 加的"。
 * 2. **口径必须与 V1/V2 区分**：{@code MaterialStockMapper} 里已有三套写入策略
 *    （入库 CAS / V1 行锁 / V2 条件更新），每套都带"不要合并"的注释。
 *    本类新增的 `>= quantity` 条件更新与其中任何一套都**不同**：它服务于
 *    「跨服务全局事务内的出库」，并发正确性由「WHERE available_qty >= quantity」保证
 *    （防超卖最后防线），而**不**依赖行锁也不依赖 Redis 预扣。
 *    放进公共 Mapper 会让那句"两套并存"的注释变成"四套并存"，破坏原有对照关系。
 * 3. **与 Seata AT 的配合需要显式可查**：出库的写操作必须全部经过被 Seata 代理的数据源
 *    （见 {@code ProjectCostMapper} 类注释）。本类的方法都是注解 SQL，天然经过；
 *    单独成类后，"哪些写入参与 AT"在代码上可枚举。
 *
 * ========== 为什么叫 SeataStockMapper 而不是 StockXxxMapper（命名说明） ==========
 * 前缀 {@code Seata} 只表明「服务于 Seata 出库场景」，**不是** ITC/Seata 客户端类；
 * 本类与 RPC 无关（那是 {@code ProjectCostApi}），就是一次本地 DB 访问。
 * 这样命名是为了让"哪些库存写入参与全局事务"在代码上可枚举。
 *
 * @author buildcloud
 */
@Mapper
public interface SeataStockMapper {

    /**
     * 按「项目 + 物料」查询库存行（出库前置校验用，不加锁）
     *
     * 为什么这里要显式写 tenant_id 条件：本方法走**原生 @Select**，
     * 而出库链路的全局事务由 material 发起、多租户上下文已由租户插件在连接上绑定
     * （{@code TenantLineInnerInterceptor} 仍会追加 tenant_id）。
     * 因此**不要**手写 tenant_id —— 与 {@link MaterialStockMapper#selectByProjectIdAndMaterialIdForUpdate} 同口径。
     * 强调这一点的原因是：这里若是 COPY 出别的模块的 SQL 而把 tenant_id 抄进来，
     * 会变成两遍条件且第二遍绑定不到参数。
     *
     * @param id 库存编号
     * @return 库存行；不存在或已逻辑删除返回 null
     */
    @Select("SELECT id, project_id, material_id, available_qty, locked_qty, version, remark, "
            + "tenant_id, creator, create_time, updater, update_time, deleted "
            + "FROM bc_material_stock WHERE id = #{id} AND deleted = 0")
    MaterialStockDO selectByIdForOutbound(@Param("id") Long id);

    /**
     * 按「项目 + 物料」查询库存行（由业务唯一键定位，出库前拿 id 与可用量）
     *
     * @param projectId  项目编号
     * @param materialId 物料编号
     * @return 库存行；不存在返回 null
     */
    @Select("SELECT id, project_id, material_id, available_qty, locked_qty, version, remark, "
            + "tenant_id, creator, create_time, updater, update_time, deleted "
            + "FROM bc_material_stock "
            + "WHERE project_id = #{projectId} AND material_id = #{materialId} AND deleted = 0")
    MaterialStockDO selectByProjectAndMaterialForOutbound(@Param("projectId") Long projectId,
                                                          @Param("materialId") Long materialId);

    /**
     * **出库扣减**（防超卖第二道防线：条件更新，影响 0 行即余额不足）
     *
     * <pre>
     *   UPDATE bc_material_stock
     *      SET available_qty = available_qty - #{quantity},
     *          version       = version + 1,
     *          update_time   = NOW()
     *    WHERE project_id = #{projectId} AND material_id = #{materialId}
     *      AND available_qty >= #{quantity} AND deleted = 0
     * </pre>
     *
     * 与 {@code MaterialStockMapper#reduceAvailableQtyByBusinessKey} 的**唯一区别**是在
     * Seata 全局事务里执行：本语句提交（本地事务提交）时，Seata 已经把这一行的
     * 前/后镜像写进 undo_log，因此全局回滚时能精确还原。
     *
     * 为什么复用同一形状的 SQL 而不调用既有方法：既有方法是另一个 Mapper 上的，
     * 调用它会把 W6 的改动写进 W4/W5 的文件（见类注释第 1 点）。
     * SQL 形状照抄是为了口径一致——**改动其中一处必须同步另一处**，
     * 单测 `testOutbound_insufficientStock_*` 会钉住"影响 0 行 = 余额不足"的语义。
     *
     * @return 影响行数（1 成功；0 = 可用量不足或库存行不存在/已删除）
     */
    @Update("UPDATE bc_material_stock "
            + "SET available_qty = available_qty - #{quantity}, version = version + 1, update_time = NOW() "
            + "WHERE project_id = #{projectId} AND material_id = #{materialId} "
            + "AND available_qty >= #{quantity} AND deleted = 0")
    int reduceAvailableQtyForOutbound(@Param("projectId") Long projectId,
                                      @Param("materialId") Long materialId,
                                      @Param("quantity") BigDecimal quantity);

    /**
     * **出库回库**（退料 / 冲正 / 全局回滚之外的业务回补）：按业务唯一键原子累加
     *
     * 与 {@link #reduceAvailableQtyForOutbound} 对称；**只增不减、无 `>=` 条件**：
     * 回补不会把库存变成负，唯一要防的是重复回补（由调用方的状态机与冲正流水存在性保证）。
     *
     * @return 影响行数（1 成功；0 = 库存行不存在/已删除）
     */
    @Update("UPDATE bc_material_stock "
            + "SET available_qty = available_qty + #{quantity}, version = version + 1, update_time = NOW() "
            + "WHERE project_id = #{projectId} AND material_id = #{materialId} AND deleted = 0")
    int increaseAvailableQtyForOutbound(@Param("projectId") Long projectId,
                                        @Param("materialId") Long materialId,
                                        @Param("quantity") BigDecimal quantity);

}
