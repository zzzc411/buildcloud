package com.buildcloud.project.dal.mysql.report;

import com.buildcloud.project.api.report.dto.PaymentReportRowDTO;
import com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 报表数据源 Mapper（**只读**，plan-w6 Phase 3：报表中心经 RPC 拉明细，本 Mapper 是提供方）
 *
 * ========== 为什么单独建一个 Mapper 而不是往现有 Mapper 里塞方法 ==========
 *
 * 1. **职责边界**：{@code ProjectCostMapper} 的每条 SQL 都在维护"账"（原子累加、首插幂等），
 *    加进来一条报表查询会让"写账的类"同时承担"读报表"的职责，改账务 SQL 时要做无关的连带验证；
 * 2. **查询形态完全不同**：报表要的是**游标分页**（{@code (create_time, id)} 二元组推进）+
 *    只投影报表列；现有 Mapper 要么按主键查、要么按分页 VO 查（OFFSET 语义）。
 *    混在一起最容易发生的错误是"顺手复用了分页方法"，导出翻到第 200 页时才发现性能塌方。
 *
 * ========== 结果直接映射成 RPC DTO（不经过 DO） ==========
 *
 * {@code @Select} + 返回值类型 = RPC DTO，MyBatis 按 {@code map-underscore-to-camel-case=true}
 * 把 {@code project_id → projectId} 直接填进 DTO。这样做的两个理由：
 * <ul>
 *   <li>DO 里有一堆报表不需要的字段（creator/updater/deleted…），DO→DTO 的 BeanUtils 转换只是白做功；</li>
 *   <li>{@code bc_contract_payment_record} 没有 {@code project_id} 列，投影必须经过 join 后的别名，
 *       用 DO 接反而要再拼一层。</li>
 * </ul>
 *
 * ========== 多租户与逻辑删除：**这两条必须自己写** ==========
 *
 * 注解 {@code @Select} 的 SQL 会被基座的 {@code TenantLineInnerInterceptor} 加工（自动追加
 * {@code tenant_id = ?}），但**逻辑删除不会**——{@code deleted = 0} 必须显式写进 WHERE。
 * 漏掉 {@code deleted = 0} 会把已删的归集行/流水行导进报表，金额对不上且极难发现。
 *
 * ========== 游标 SQL 为什么写成 OR 而不是 {if} 拼串 ==========
 *
 * {@code (create_time > #{cursorTime}) OR (create_time = #{cursorTime} AND id > #{cursorId})}
 * 在 cursorTime 为 null 时（首页）需要整体跳过——用 {@code <script><if>} 拼，
 * 好处是首页 SQL 里没有多余的 OR 恒真条件（该条件会让优化器放弃索引范围扫描）。
 * 这不是微优化：百万行表上，首页用不上索引就是全表扫描，导出第一个 5000 行就要几十秒。
 *
 * @author buildcloud
 */
@Mapper
public interface ReportSourceMapper {

    /**
     * 项目成本明细的**游标分页**查询
     *
     * 排序 (create_time, id) 与 WHERE 的游标条件同序，命中 {@code idx_update_time} 类索引即可顺序扫描；
     * 若某环境缺该索引，至少仍有 (project_id) 维度的过滤兜底。
     *
     * @param cond 过滤 + 游标条件
     * @param limit 本次拉取行数（调用方已做上限保护）
     * @return 明细行，按 (create_time, id) 升序
     */
    @Select("<script>"
            + "SELECT id, project_id, cost_type, amount, update_time "
            + "FROM bc_project_cost "
            + "WHERE deleted = 0 "
            + "<if test='cond.projectId != null'> AND project_id = #{cond.projectId} </if>"
            + "<if test='cond.beginTime != null'> AND update_time &gt;= #{cond.beginTime} </if>"
            + "<if test='cond.endTime != null'> AND update_time &lt;= #{cond.endTime} </if>"
            + "<if test='cond.lastCreateTime != null'>"
            + "  AND (update_time &gt; #{cond.lastCreateTime} "
            + "       OR (update_time = #{cond.lastCreateTime} AND id &gt; #{cond.lastId})) "
            + "</if>"
            + "ORDER BY update_time ASC, id ASC "
            + "LIMIT #{limit}"
            + "</script>")
    List<ProjectCostReportRowDTO> selectProjectCostPage(@Param("cond") ReportQueryCondDTO cond,
                                                        @Param("limit") int limit);

    /**
     * 收付款明细的**游标分页**查询（经 bc_contract 关联出 project_id）
     *
     * 用 {@code LEFT JOIN}：合同未挂项目（project_id 为 null）的流水也要出现在报表里，
     * 只是 projectId 列为空——用 INNER JOIN 会静默漏掉这些行，而"漏行"比"多一行空项目"严重得多。
     *
     * 多租户：两个表都是 TenantBaseDO，插件会分别给主表和 join 表追加 tenant_id 条件。
     *
     * @param cond 过滤 + 游标条件（bizType 对应收付款类型 1-收款 2-付款）
     * @param limit 本次拉取行数
     * @return 明细行，按 (create_time, id) 升序
     */
    @Select("<script>"
            + "SELECT r.id AS id, r.contract_id AS contractId, c.project_id AS projectId, "
            + "       r.type AS type, r.amount AS amount, r.approval_no AS approvalNo, "
            + "       r.pay_date AS payDate, r.create_time AS createTime "
            + "FROM bc_contract_payment_record r "
            + "LEFT JOIN bc_contract c ON c.id = r.contract_id AND c.deleted = 0 "
            + "WHERE r.deleted = 0 "
            + "<if test='cond.projectId != null'> AND c.project_id = #{cond.projectId} </if>"
            + "<if test='cond.bizType != null'> AND r.type = #{cond.bizType} </if>"
            + "<if test='cond.beginTime != null'> AND r.create_time &gt;= #{cond.beginTime} </if>"
            + "<if test='cond.endTime != null'> AND r.create_time &lt;= #{cond.endTime} </if>"
            + "<if test='cond.lastCreateTime != null'>"
            + "  AND (r.create_time &gt; #{cond.lastCreateTime} "
            + "       OR (r.create_time = #{cond.lastCreateTime} AND r.id &gt; #{cond.lastId})) "
            + "</if>"
            + "ORDER BY r.create_time ASC, r.id ASC "
            + "LIMIT #{limit}"
            + "</script>")
    List<PaymentReportRowDTO> selectPaymentPage(@Param("cond") ReportQueryCondDTO cond,
                                                @Param("limit") int limit);

}
