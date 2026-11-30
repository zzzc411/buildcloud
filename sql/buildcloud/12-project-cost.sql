-- =====================================================================================
-- 筑云 BuildCloud · 项目成本归集表建表脚本（plan-w6 Phase 1：Seata AT 跨服务场景）
-- 表：bc_project_cost（项目 × 成本类型 一行，累计金额）
-- 依据：spec v1.2 §6.4「审批通过回调链路——buildcloud-material 出库扣减 +
--       buildcloud-project 项目成本归集更新（跨服务）」
--       + AGENTS §4（BaseDO 六字段）+ R-8（DO extends TenantBaseDO）
--       + spec §5.4 / plan-w6 Phase 3（三类汇总查询之「项目成本」，本表是其明细落点）
--
-- 可重复执行：CREATE TABLE IF NOT EXISTS，不含 DROP；索引内联在 CREATE TABLE 内。
-- 执行：
--   docker cp sql/buildcloud/12-project-cost.sql bc-mysql:/tmp/12-project-cost.sql
--   docker exec bc-mysql bash -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 \
--       -D ruoyi-vue-pro < /tmp/12-project-cost.sql'
--   ⚠️ PowerShell 不支持 `<` 重定向，重定向必须放进容器内 shell（lessons-learned L1-1b）；
--   ⚠️ 必须带 --default-character-set=utf8mb4（lessons-learned L2-10）。
--
-- ========== 一、为什么归集表是「项目 × 成本类型」而不是「每笔流水一行」 ==========
--   每笔出库都要更新项目成本，如果每笔一行明细，跨服务写的就是一张只增不改的流水表，
--   那么「项目成本」每次查询都要 SUM——而成本正是报表域最热的聚合口径（W6 Phase 3）。
--   归集表（一行累计、原子 +amount）把聚合成本前移到写入侧：
--     - 写：一条 `UPDATE ... SET amount = amount + ?` 的原子累加，天然并发安全；
--     - 读：一条主键/唯一键定位，无聚合。
--
--   **为什么不做「先 SELECT 再 SET amount=新值」**：那是读-改-写，两个并发出库会互相覆盖
--   （丢失更新）。必须写成 SQL 自引用累加（见 ProjectCostMapper#accumulateAmount），
--   这与 StockServiceImpl 的入库 CAS 是同一类思路，区别只是这里不需要 version：
--   AT 模式下全局锁已经保证了同一行的串行（见 design-seata.md「全局锁」一节）。
--
-- ========== 二、为什么没有 breakdown/明细字段 ==========
--   明细就在 material 侧的 bc_stock_log（biz_type=2 申领扣减，带 project_id 与金额口径），
--   归集表的职责只有「项目此刻成本是多少」。把明细冗余进来会立刻遇到
--   「明细和汇总哪个是事实来源」的二次一致性问题——这正是本 Phase 要避免的东西。
--
-- ========== 三、cost_type 的取值与唯一键 ==========
--   uk_project_cost(tenant_id, project_id, cost_type)：同一项目同一成本类型只有一行。
--   成本类型先只落「材料成本(1)」一种，其余（人工/机械/分包/其他）在 W7-W8 业务扩展时追加，
--   届时**不需要改表**（加的是行，不是列）——这是选「类型放行」而不是「类型放列」的理由。
-- =====================================================================================

-- ------------------------------------------------------------------------------------
-- bc_project_cost —— 项目成本归集（项目 × 成本类型 一行）
--
-- cost_type：1-材料成本（本 Phase 唯一写入方：material 服务的出库回调）2-人工 3-机械 4-分包 5-其他
--            （枚举见 com.buildcloud.project.enums.project.ProjectCostTypeEnum）
-- amount   ：累计金额（元），decimal(18,2)——与 bc_contract.amount 同精度口径
-- =====================================================================================
CREATE TABLE IF NOT EXISTS `bc_project_cost`
(
    `id`             bigint        NOT NULL AUTO_INCREMENT COMMENT '成本归集编号（主键）',
    `project_id`     bigint        NOT NULL COMMENT '项目编号（bc_project.id）',
    `cost_type`      tinyint       NOT NULL COMMENT '成本类型：1-材料成本 2-人工 3-机械 4-分包 5-其他',
    `amount`         decimal(18, 2) NOT NULL DEFAULT 0.00 COMMENT '累计金额（元）；原子累加，禁止读-改-写',
    -- ---- BaseDO 六字段（DO extends TenantBaseDO，AGENTS R-8）----
    `tenant_id`      bigint        NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`        varchar(64)   DEFAULT '' COMMENT '创建者',
    `create_time`    datetime      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updater`        varchar(64)   DEFAULT '' COMMENT '更新者',
    `update_time`    datetime      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`        bit(1)        NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    -- 同一项目同一成本类型只有一行（累加 SQL 的定位键 + 并发首插的兜底）
    UNIQUE KEY `uk_project_cost` (`tenant_id`, `project_id`, `cost_type`) USING BTREE,
    -- 按项目查全部成本类型（报表「项目成本构成」）
    KEY `idx_project_id` (`project_id`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='项目成本归集表（项目 × 成本类型 一行，累计金额）';
