package com.buildcloud.project.dal.dataobject.project;

import cn.iocoder.yudao.framework.tenant.core.db.TenantBaseDO;
import com.baomidou.mybatisplus.annotation.KeySequence;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.math.BigDecimal;

/**
 * 项目成本归集 DO（**Seata AT 跨服务场景的参与方写入目标**，plan-w6 Phase 1）
 *
 * 表 bc_project_cost 对应 spec v1.2 §6.4「buildcloud-project 项目成本归集更新」，
 * 建表见 sql/buildcloud/12-project-cost.sql。
 *
 * 继承 {@link TenantBaseDO}（AGENTS R-8）：表含 tenant_id 列，基座多租户插件只对该基类的子类
 * 自动追加 tenant_id 条件。**这一条在本表上格外重要**：归集金额是钱，
 * 少了 tenant_id 条件就是跨租户改钱（AT 的 undo_log 里也会带着错误的前镜像）。
 *
 * ========== 为什么没有 version 乐观锁列 ==========
 * 与 {@link com.buildcloud.project.dal.dataobject.project.ProjectDO} 一样，本表的写入只有
 * 「SQL 自引用累加」（{@code amount = amount + ?}）一种形态，不是读-改-写，
 * 因此不存在丢失更新，也就不需要 CAS 版本号。并发控制分两层：
 * - 单服务内：MySQL 行锁（InnoDB 对 UPDATE 自动加排他锁）；
 * - 跨服务（全局事务内）：Seata 的**全局锁**（同一行在所有服务的 AT 分支间串行，
 *   见 docs/architecture/design-seata.md「全局锁与隔离级别」）。
 *
 * @author buildcloud
 */
@TableName("bc_project_cost")
@KeySequence("bc_project_cost_seq") // 用于 Oracle、PostgreSQL、Kingbase、DB2、H2 数据库的主键自增；MySQL 走 AUTO_INCREMENT
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectCostDO extends TenantBaseDO {

    /**
     * 成本归集编号（主键）
     */
    @TableId
    private Long id;

    /**
     * 项目编号（bc_project.id）
     */
    private Long projectId;

    /**
     * 成本类型，取值见 {@link com.buildcloud.project.enums.project.ProjectCostTypeEnum}
     */
    private Integer costType;

    /**
     * 累计金额（元）
     *
     * 只由 SQL 原子累加维护（{@code amount = amount + ?}），**禁止**在应用层
     * 「查出来 + 加 + updateById」——那是有名的丢失更新写法。
     */
    private BigDecimal amount;

}
