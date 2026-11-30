-- =====================================================================================
-- 成本归集（W6-P1 Seata AT 参与方）单元测试专用 H2 建表脚本（MODE=MYSQL）
-- 表：bc_project_cost
--
-- 为什么独立成文件（而不是写进 create_tables.sql）：
--   create_tables.sql 是 W3-P2 的私有文件（文件头已声明"由 W3-P2 维护"），
--   并行 worker 追加它会造成两边 diff 冲突（L3-17）。本 Phase 只需一张新表，
--   自带脚本即可闭环。
--
-- 与生产脚本的口径：字段与 sql/buildcloud/12-project-cost.sql 严格一致
--   （列名/类型/可空性/默认值/精度）。尤其 amount 必须是 decimal(18,2)——
--   写成 decimal(18,4) 会让"2 位小数金额"的断言假绿。
--
-- 幂等：先 DROP 再 CREATE（测试隔离靠重建表，不靠 clean.sql）。
-- =====================================================================================

DROP TABLE IF EXISTS "bc_project_cost";

CREATE TABLE IF NOT EXISTS "bc_project_cost"
(
    "id"          bigint         NOT NULL AUTO_INCREMENT,
    "project_id"  bigint         NOT NULL,
    "cost_type"   tinyint        NOT NULL,
    "amount"      decimal(18, 2) NOT NULL DEFAULT 0.00,
    "tenant_id"   bigint         NOT NULL DEFAULT 0,
    "creator"     varchar(64)    DEFAULT '',
    "create_time" datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updater"     varchar(64)    DEFAULT '',
    "update_time" datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted"     bit(1)         NOT NULL DEFAULT 0,
    PRIMARY KEY ("id"),
    CONSTRAINT "uk_project_cost" UNIQUE ("tenant_id", "project_id", "cost_type")
);
