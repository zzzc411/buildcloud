-- =====================================================================================
-- Seata 出库链路（W6-P1）单元测试专用 H2 建表脚本（MODE=MYSQL）
-- 表：undo_log
--
-- 为什么单测里也要建 undo_log（**这张表在单测里不会被写入**）：
--   单测跑的是「发起方本地事务 + 参与方 Feign 替身」，没有真实的 TC 与数据源代理，
--   所以不会有 undo_log 行。这里建它只有一个目的：
--   让「表不存在时链路会不会炸」这件事在单测里就被排除——真实环境里 undo_log 缺表时
--   Seata 的报错发生在**本地事务提交阶段**（Table 'ruoyi-vue-pro.undo_log' doesn't exist），
--   表现是"业务 SQL 明明写对了，却每次提交都失败"。提前建表能确保单测失败一定不是这个原因。
--
-- 字段与 sql/buildcloud/11-undo-log.sql 严格一致（官方 DDL），改生产脚本时同步本文件。
-- =====================================================================================

DROP TABLE IF EXISTS "undo_log";

CREATE TABLE IF NOT EXISTS "undo_log"
(
    "branch_id"     bigint       NOT NULL,
    "xid"           varchar(128) NOT NULL,
    "context"       varchar(128) NOT NULL,
    "rollback_info" blob         NOT NULL,
    "log_status"    int          NOT NULL,
    "log_created"   timestamp    NOT NULL,
    "log_modified"  timestamp    NOT NULL,
    PRIMARY KEY ("branch_id"),
    CONSTRAINT "ux_undo_log" UNIQUE ("xid", "branch_id")
);
