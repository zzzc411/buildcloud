package com.buildcloud.material.dal.mysql.report;

import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 材料消耗数据源 Mapper（**只读**，plan-w6 Phase 3：报表中心经 RPC 拉明细，本 Mapper 是提供方）
 *
 * ========== 为什么单独建类，而不是复用 StockLogMapper ==========
 *
 * {@code StockLogMapper} 服务于「按项目看流水」的管理端语义（分页 VO + 倒序展示）。
 * 报表要的是**正序游标推进 + 只投影报表列 + 业务类型白名单**，缠在一起会让两条链路互相牵制：
 * 报表想加一列要动管理端的 Mapper，管理端改排序会让导出游标错乱。
 *
 * ========== biz_type 白名单（为什么写死在 SQL 里） ==========
 *
 * 材料消耗 = 申领扣减(2) + 冲正(4)。入库(1)、退回(3) 不是消耗：
 * <ul>
 *   <li>入库(1)：数量增加，是供给不是消耗；</li>
 *   <li>退回(3)：退还入库，正数，不产生消耗。</li>
 * </ul>
 * 这与 {@code StockBizTypeEnum} 的口径一致，写在 SQL 里而不是写成调用参数：
 * 一旦变成参数，报表侧就可能被传入 biz_type=1，"材料消耗"就会把入库也算成消耗，
 * 而这两个数字在界面上长得一模一样（都是正数），错了很难看出来。
 *
 * ========== deleted = 0 必须显式写 ==========
 *
 * 注解 SQL 不经过 MyBatis-Plus 逻辑删除的自动拼接；漏掉会把已删流水算进消耗。
 * tenant_id 由多租户插件自动追加（**不要手写**，手写会变成双条件，参考
 * {@code ProjectCostMapper#insertOrAccumulate} 的注释）。
 *
 * ========== 分片兼容性（W6 Phase 2 并行交付，本 Phase 不改分片配置） ==========
 *
 * 本 SQL 的两个条件都**带 project_id**（当 projectId 非空时）或以 create_time 为范围，
 * 这是 {@code bc_stock_log} 分片键（project_id）友好的写法：
 * 带分片键 → 路由到单库单表；不带分片键但带时间范围 → ShardingSphere 广播到全部片后归并。
 * 后者在百万行表上是慢查询，所以**导出的分片任务保证 projectId 一定被下推**
 * （见 design-async-report.md「分片策略」）。W6-P2 交付的查询拦截若拒绝无分片键查询，
 * 本接口会得到明确报错而不是错数据——这正是我们要的行为。
 *
 * @author buildcloud
 */
@Mapper
public interface MaterialReportSourceMapper {

    /**
     * 材料消耗明细的**游标分页**查询
     *
     * 排序 (create_time, id) 与游标条件同序。索引口径：
     * {@code idx_project_create(project_id, create_time)} 覆盖"带项目"的主路径。
     *
     * @param cond 过滤 + 游标条件
     * @param limit 本次拉取行数（调用方已做上限保护）
     * @return 明细行，按 (create_time, id) 升序
     */
    @Select("<script>"
            + "SELECT id AS id, project_id AS projectId, material_id AS materialId, "
            + "       biz_type AS bizType, biz_no AS bizNo, quantity AS quantity, create_time AS createTime "
            + "FROM bc_stock_log "
            + "WHERE deleted = 0 AND biz_type IN (2, 4) "
            + "<if test='cond.projectId != null'> AND project_id = #{cond.projectId} </if>"
            + "<if test='cond.materialId != null'> AND material_id = #{cond.materialId} </if>"
            + "<if test='cond.beginTime != null'> AND create_time &gt;= #{cond.beginTime} </if>"
            + "<if test='cond.endTime != null'> AND create_time &lt;= #{cond.endTime} </if>"
            + "<if test='cond.lastCreateTime != null'>"
            + "  AND (create_time &gt; #{cond.lastCreateTime} "
            + "       OR (create_time = #{cond.lastCreateTime} AND id &gt; #{cond.lastId})) "
            + "</if>"
            + "ORDER BY create_time ASC, id ASC "
            + "LIMIT #{limit}"
            + "</script>")
    List<MaterialConsumeReportRowDTO> selectMaterialConsumePage(@Param("cond") MaterialConsumeQueryCondDTO cond,
                                                               @Param("limit") int limit);

}
