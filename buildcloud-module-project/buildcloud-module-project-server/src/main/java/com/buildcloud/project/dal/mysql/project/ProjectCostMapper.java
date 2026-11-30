package com.buildcloud.project.dal.mysql.project;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import com.buildcloud.project.dal.dataobject.project.ProjectCostDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

/**
 * 项目成本归集 Mapper
 *
 * 继承基座 {@link BaseMapperX}（分页/单条查询封装），写入全部走**显式 SQL**：
 * 归集金额只有「原子累加」一种写形态，用 {@code updateById} 会退化成丢失更新
 * （见 {@link ProjectCostDO} 的类注释）。
 *
 * ========== 与 Seata AT 的配合（本类最容易踩的点） ==========
 * AT 模式要求**所有参与全局事务的写操作都经过 Seata 代理的数据源**，
 * 代理才能在执行前后各查一次这一行（生成前/后镜像）并写入 undo_log。
 * 本类的两条 SQL 都是普通 JDBC 语句（注解 SQL），经过的是同一个 Druid 连接 → 同一个被代理的
 * DataSource，因此**不需要任何额外代码**即可纳入 AT 分支。
 * 反过来，如果某条写入走了另一套未代理的数据源（例如裸 JdbcTemplate 绑定了别的库），
 * 它就不会被回滚——这是排查「全局回滚了但某个字段没回去」的第一现场。
 *
 * @author buildcloud
 */
@Mapper
public interface ProjectCostMapper extends BaseMapperX<ProjectCostDO> {

    /**
     * 按「项目 + 成本类型」查询归集行
     *
     * 租户隔离由基座多租户插件在 SQL 层自动追加 tenant_id（DO extends TenantBaseDO，R-8）。
     *
     * @param projectId 项目编号
     * @param costType  成本类型
     * @return 归集行；不存在返回 null
     */
    default ProjectCostDO selectByProjectIdAndCostType(Long projectId, Integer costType) {
        return selectOne(ProjectCostDO::getProjectId, projectId,
                ProjectCostDO::getCostType, costType);
    }

    /**
     * **原子累加**累计金额（并发安全，无丢失更新）
     *
     * <pre>
     *   UPDATE bc_project_cost
     *      SET amount = amount + #{delta}, update_time = NOW()
     *    WHERE project_id = #{projectId} AND cost_type = #{costType} AND deleted = 0
     * </pre>
     *
     * 为什么把 `amount = amount + delta` 写成**自引用**：让「读旧值 → 加 → 写回」发生在数据库内部
     * （InnoDB 对该行加排他锁直到事务结束），应用层不参与，因此两个并发出库不会互相覆盖。
     * 这与 {@code MaterialStockMapper#updateAvailableQtyIncrWithVersion} 的 self-reference 是同一手法，
     * 区别只是本表不需要 CAS 版本号（没有读-改-写就没有版本冲突）。
     *
     * `deleted = 0` 必须显式写：注解 SQL 不经过 MyBatis-Plus 逻辑删除的自动拼接。
     * `tenant_id` 由多租户插件自动追加（**不要手写**，手写会变成两遍条件）。
     *
     * @param projectId 项目编号
     * @param costType  成本类型
     * @param delta     本次增量（正数累加；冲正时传负数）
     * @return 影响行数（1 成功；0 表示归集行不存在/已逻辑删除 → 调用方转入首插）
     */
    @Update("UPDATE bc_project_cost SET amount = amount + #{delta}, update_time = NOW() "
            + "WHERE project_id = #{projectId} AND cost_type = #{costType} AND deleted = 0")
    int accumulateAmount(@Param("projectId") Long projectId,
                         @Param("costType") Integer costType,
                         @Param("delta") BigDecimal delta);

    /**
     * 首次归集：插入归集行（amount = 首次金额）
     *
     * 为什么用 {@code INSERT ... ON DUPLICATE KEY UPDATE amount = amount + #{amount}}
     * 而不是「先查不存在再 insert」：
     * 后者在并发首插下会撞唯一键 {@code uk_project_cost}（两个出库同时发现"没有这一行"）。
     * 把「插或加」压进**一条语句**由唯一键决定分支，既消掉竞态，也少一次往返；
     * 撞键时走 UPDATE 分支同样只加一次，不会因为重试把金额加两遍。
     *
     * ========== tenant_id 为什么**不写**在列清单里（评审改过一版，别写回去） ==========
     * 基座 {@code TenantLineInnerInterceptor} 会改写 INSERT：往列清单与 VALUES 各追加一个 tenant_id
     * （值取 {@code TenantContextHolder.getRequiredTenantId()}）。如果这里**手写** `tenant_id` 并给常量 0：
     * <pre>
     *   手写：INSERT INTO bc_project_cost (..., tenant_id, ...) VALUES (..., 0, ...)
     *   插件：INSERT INTO bc_project_cost (..., tenant_id, ..., tenant_id) VALUES (..., 0, ..., <当前租户>)
     * </pre>
     * 两个后果，都是账务级的：
     * ① 列重复，MySQL 直接报 "Column 'tenant_id' specified twice"（所有首笔归集都失败）；
     * ② 即便某版本插件容忍重复，**写进去的是常量 0 而不是当前租户**，多租户下数据错归属。
     * 正确姿势：**列清单里不出现 tenant_id**，交给插件补齐；这也是本项目所有 Mapper 的既有口径。
     *
     * `create_time/update_time` 显式给值：注解 SQL 不经过 MyBatis-Plus 的自动填充，
     * 不写会落到 DDL 默认值（也能用，但会与 DO 的期望值不一致，测试里的时间断言会莫名失败）。
     *
     * ========== 为什么用 #{amount} 而不是 VALUES(amount) ==========
     * MySQL 8.0.20 起 `VALUES(col)` 在 ON DUPLICATE KEY UPDATE 中被标记为弃用（仍可用，会在
     * 升级 9.x 时移除）。这里直接复用同一条语句的参数占位符 `#{amount}`——语义完全等价
     * （累加的就是本次准备插入的那个值），且不依赖弃用语法。H2 与 MySQL 都支持这一写法。
     *
     * @param projectId 项目编号
     * @param costType  成本类型
     * @param amount    首次金额
     * @return 影响行数（1 插入；2 撞键转更新）
     */
    @Insert("INSERT INTO bc_project_cost (project_id, cost_type, amount, creator, create_time, updater, update_time, deleted) "
            + "VALUES (#{projectId}, #{costType}, #{amount}, 'rpc', NOW(), 'rpc', NOW(), 0) "
            + "ON DUPLICATE KEY UPDATE amount = amount + #{amount}, update_time = NOW()")
    int insertOrAccumulate(@Param("projectId") Long projectId,
                           @Param("costType") Integer costType,
                           @Param("amount") BigDecimal amount);

    /**
     * 查询累计金额（读已提交口径）
     *
     * 供 RPC 返回值与集成测试断言用；不在该行上加锁（查询不需要参与回滚）。
     *
     * @param projectId 项目编号
     * @param costType  成本类型
     * @return 累计金额；不存在返回 null
     */
    @Select("SELECT amount FROM bc_project_cost "
            + "WHERE project_id = #{projectId} AND cost_type = #{costType} AND deleted = 0")
    BigDecimal selectAmount(@Param("projectId") Long projectId, @Param("costType") Integer costType);

}
