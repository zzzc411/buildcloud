-- =====================================================================================
-- 报表域单元测试专用 H2 建表脚本（MODE=MYSQL）——bc_report_job
--
-- 为什么独立成文件：
--   create_tables.sql / clean.sql 是 BaseDbUnitTest 的共享入口，谁改谁冲突；
--   报表域自备脚本，测试类用
--   @Sql(scripts = "/sql/report-test-tables.sql", executionPhase = BEFORE_TEST_METHOD) 引入。
--
-- 幂等 / 隔离：先 DROP 再 CREATE，每次测试方法前置阶段重建表 = 天然清数据。
-- （不能先 DELETE：首次执行时表还不存在，DELETE 直接报 Table not found。）
--
-- 字段口径：与 sql/buildcloud/15-report-job.sql 严格一致（列名/类型/可空性/默认值）。
--          不一致会导致「单测绿、真库红」——尤其 status/progress 这类被状态机读写的列。
--
-- 与生产 DDL 的两处**有意差异**（都在这里显式说明，避免被当成漂移）：
--   1. 去掉 uk_job_no 上的 tenant_id 前缀：H2 单测不启用多租户插件（application-unit-test.yaml
--      里 yudao.tenant.enable=false），tenant_id 恒为默认值 0，前缀不影响语义；
--      **但 uk_job_no 本身保留** —— 它兜底"任务号唯一"这条业务事实，单测要能测到碰撞路径。
--   2. 不建 idx_type_hash：它服务的是"同参数去重"的等值查询，属可选的性能索引；
--      H2 上少一个索引不影响任何断言语义，且能加快建表。
-- =====================================================================================

DROP TABLE IF EXISTS "bc_report_job";

CREATE TABLE IF NOT EXISTS "bc_report_job"
(
    "id"              bigint        NOT NULL AUTO_INCREMENT,
    "job_no"          varchar(64)   NOT NULL,
    "report_type"     tinyint       NOT NULL,
    "query_params"    varchar(2048) DEFAULT NULL,
    "status"          tinyint       NOT NULL DEFAULT 0,
    "file_url"        varchar(512)  DEFAULT NULL,
    "fail_reason"     varchar(512)  DEFAULT NULL,
    "total_rows"      int           NOT NULL DEFAULT 0,
    "retry_count"     int           NOT NULL DEFAULT 0,
    "shard_index"     int           NOT NULL DEFAULT 0,
    "shard_total"     int           NOT NULL DEFAULT 1,
    "progress"        varchar(2048) DEFAULT NULL,
    "params_hash"     char(64)      DEFAULT NULL,
    "request_user_id" bigint        NOT NULL DEFAULT 0,

    "tenant_id"       bigint        NOT NULL DEFAULT 0,
    "creator"         varchar(64)   DEFAULT '',
    "create_time"     timestamp     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updater"         varchar(64)   DEFAULT '',
    "update_time"     timestamp     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deleted"         bit           NOT NULL DEFAULT FALSE,

    PRIMARY KEY ("id"),
    -- 任务号唯一：对外业务键 + 去重判别键（生产 DDL 是 uk_job_no(tenant_id, job_no) 的等价物）
    CONSTRAINT "uk_job_no" UNIQUE ("job_no")
);
