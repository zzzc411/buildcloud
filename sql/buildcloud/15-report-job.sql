-- =====================================================================================
-- 筑云 BuildCloud · 报表任务表建表脚本（plan-w6 Phase 3：异步导出 + 汇总看板）
-- 表：bc_report_job（一次导出 = 一行任务：类型 / 查询参数 / 状态机 / 文件地址 / 分片进度）
-- 依据：spec v1.2 §5.4「报表域——实体 bc_report_job（导出任务：类型/查询参数/状态/文件 URL/失败原因）」
--       + §6.5「异步报表：分片任务 + 流式写 + OSS + 通知」
--       + AGENTS §4（BaseDO 六字段）+ R-8（DO extends TenantBaseDO）
--
-- 可重复执行：CREATE TABLE IF NOT EXISTS，不含 DROP；索引与其后追加的列都走
--             「information_schema 判存在后再 ALTER」的幂等写法（见文件末尾第 2 节）。
-- 执行：
--   docker cp sql/buildcloud/15-report-job.sql bc-mysql:/tmp/15-report-job.sql
--   docker exec bc-mysql bash -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 \
--       -D ruoyi-vue-pro < /tmp/15-report-job.sql'
--   ⚠️ PowerShell 不支持 `<` 重定向，重定向必须放进容器内 shell（lessons-learned L1-1b）；
--   ⚠️ 必须带 --default-character-set=utf8mb4，否则中文注释双重编码且不可逆（L2-10）。
--
-- ========== 一、为什么任务单独落表，而不是「丢进 MQ/线程池就完事」 ==========
--   导出是**分钟级到小时级**的长任务，必须能被追问三个问题：现在跑到哪了？上次为什么失败？
--   同一个任务重复触发会不会生成两份文件？这三个问题的答案都只能是**持久化状态**，
--   放内存（Future/Map）会在服务重启后全部丢失，放 MQ 只能回答"投递成功"，
--   回答不了"导出了多少行、哪个分片没跑完"。所以任务表是异步导出的事实来源（single source of truth），
--   调度（XXL-Job 分片广播）只是它的**驱动器**，可以被重放、可以被重试，不影响任务本身。
--
-- ========== 二、状态机（0→1→2/3）与"为什么没有 QUEUED" ==========
--   0 待执行（WAITING） 建任务即落 0；调度器扫描到它才推进，所以"已提交但还没被调度"就是 0
--   1 执行中（RUNNING） CAS 0→1 抢占成功才算拿到执行权（并发触发只有一个能进）
--   2 成功  （DONE）    全部行写入 + 上传成功 + 文件 URL 回填
--   3 失败  （FAILED）  重试次数耗尽或不可重试的错误（参数非法）
--   没有独立 QUEUED 态的理由：0 态本身就是队列，任务表 + status 索引就是队列，
--   再引入一层"入队"状态只会多一次状态迁移，却不带来任何信息增量。
--
-- ========== 三、为什么 status 里没有「取消」 ==========
--   本 Phase 不做人工取消（避免"取消与执行同时发生"的竞态：执行中的分片已经写了半个文件）。
--   需要取消时的正确做法是加 status=4 + 取消标志位，并在**分片边界**检查（不在写文件中间打断），
--   这条留给需要用的时候再补，不在本 Phase 臆造。
--
-- ========== 四、分片进度为什么用 progress（JSON）而不是多列 ==========
--   分片总数是**运行期由调度器决定**的（XXL-Job 分片广播的 shardTotal = 执行器实例数，
--   可以是 1、2、4），不可能在建表时定型成 progress_0/1/2/3 四列。
--   progress 存 {"0":{"state":2,"rows":1024},"1":{"state":1,"rows":300}}，
--   重跑时只跳过 state=2 的分片（见 design-async-report.md「断点与重试」）。
--   用 JSON 而不是子表 bc_report_job_shard：
--   1) 分片数少（≤ 执行器副本数，通常 ≤ 8），不需要按分片号做 SQL 过滤/聚合；
--   2) 子表会引入"主任务行与分片行的事务边界"问题（两表不在同一原子写里），
--      而分片进度天然是**可重建**的派生数据（重跑大不了重算一片），不值得为它建强一致约束。
--
--   ⚠️ 附带结论：**多租户插件对 JSON 列无效**，所以 JSON 里**绝不能**放跨租户可复用的业务键
--   （例如文件 URL 若按 job_no 命名且 job_no 全局可猜，就会成为越权下载入口）。
--   本表 job_no 用随机 id 生成、文件目录按租户+任务号隔离，见 design-async-report.md「安全」一节。
--
-- ========== 五、shard_index / shard_total 是什么口径 ==========
--   这两个列记录**本次执行**分到哪个分片、总共有几片（XXL-Job 的 XxlJobHelper.getShardIndex/Total），
--   属于"最后一次执行的分片视图"，用于排障（"终态停在 shard=2/4"就说明第 3 片没跑完）；
--   **真正的断点进度看 progress**，不要拿这两列做断点判断——重跑时它们会被覆盖。
-- =====================================================================================

-- ------------------------------------------------------------------------------------
-- 1) bc_report_job —— 异步导出任务
--    job_no          ：任务号（对外可见的稳定业务键，唯一）；文件目录也用它做隔离
--    report_type     ：报表类型，取值见 ReportTypeEnum（1-项目成本明细 2-材料消耗明细 3-收付款明细）
--    query_params    ：JSON 查询参数（时间区间 / 项目 / 业务类型…），与 report_type 一起决定导出口径
--    status          ：0-待执行 1-执行中 2-成功 3-失败
--    file_url        ：成功后回填的可下载地址（基座 FileApi 返回的完整 URL）
--    fail_reason     ：失败原因（截断到 512 字符，完整栈在日志里）
--    total_rows      ：本次已写入的总行数（所有分片之和）
--    retry_count     ：已重试次数（调度器每次重新抢占 +1，超阈值置 3-FAILED）
--    shard_index /
--    shard_total     ：最后一次执行的分片视图（排障用；断点看 progress）
--    progress        ：分片进度 JSON，见文件头第 4 节
--    params_hash     ：query_params 的 SHA-256，用于「同一人同一口径重复提交」的短期去重
-- ------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `bc_report_job`
(
    `id`             bigint       NOT NULL AUTO_INCREMENT COMMENT '任务编号（主键）',
    `job_no`         varchar(64)  NOT NULL COMMENT '任务号（对外可见的业务键，唯一）',
    `report_type`    tinyint      NOT NULL COMMENT '报表类型：1-项目成本明细 2-材料消耗明细 3-收付款明细',
    `query_params`   varchar(2048) DEFAULT NULL COMMENT '查询参数（JSON）',
    `status`         tinyint      NOT NULL DEFAULT 0 COMMENT '状态：0-待执行 1-执行中 2-成功 3-失败',
    `file_url`       varchar(512)  DEFAULT NULL COMMENT '导出文件下载地址（成功后回填）',
    `fail_reason`    varchar(512)  DEFAULT NULL COMMENT '失败原因（成功时为空）',
    `total_rows`     int          NOT NULL DEFAULT 0 COMMENT '已导出行数（全部分片之和）',
    `retry_count`    int          NOT NULL DEFAULT 0 COMMENT '已重试次数',
    `shard_index`    int          NOT NULL DEFAULT 0 COMMENT '最后执行所在分片号（0 基）',
    `shard_total`    int          NOT NULL DEFAULT 1 COMMENT '最后执行的分片总数',
    `progress`       varchar(2048) DEFAULT NULL COMMENT '分片进度 JSON：{"0":{"state":2,"rows":100}}',
    `params_hash`    char(64)      DEFAULT NULL COMMENT '查询参数 SHA-256（短期重复提交去重）',
    `request_user_id` bigint      NOT NULL DEFAULT 0 COMMENT '发起人用户编号（站内信通知对象）',
    -- ---- BaseDO 六字段（DO extends TenantBaseDO，AGENTS R-8）----
    `tenant_id`      bigint       NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`        varchar(64)   DEFAULT '' COMMENT '创建者',
    `create_time`    datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updater`        varchar(64)   DEFAULT '' COMMENT '更新者',
    `update_time`    datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`        bit(1)       NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    -- 任务号唯一：对外接口的路由键，也是"重复提交"的判别键之一
    UNIQUE KEY `uk_job_no` (`job_no`) USING BTREE,
    -- 调度器扫描的两条主路径：
    --   ① 按状态捞任务（0 待执行 / 1 执行中判僵尸 / 3 失败可重试）
    --   ② 按状态 + 创建时间排序取最早的（FIFO，避免大任务饥饿）
    KEY `idx_status_create` (`status`, `create_time`) USING BTREE,
    -- 按人查自己的导出历史（前端"我的导出"列表，最热查询，全分页无深翻页压力）
    KEY `idx_tenant_user_create` (`tenant_id`, `request_user_id`, `create_time`) USING BTREE,
    -- 去重：同租户 + 同类型 + 同参数，在时间窗口内视为同一任务
    KEY `idx_type_hash` (`report_type`, `params_hash`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='报表异步导出任务表（spec §5.4）';

-- ------------------------------------------------------------------------------------
-- 2) 幂等补列（老库升级路径）
--    上面的 CREATE TABLE 只对"新库"生效；如果某台环境已经建过早期版本的 bc_report_job，
--    CREATE TABLE IF NOT EXISTS 会整句跳过，新加的列就不会出现。这里用 information_schema
--    判存在后再 ALTER，保证脚本在**任何**历史状态上重复执行都收敛到同一结构。
--    只补"后加"的列（retry_count / progress / params_hash / request_user_id），
--    基座新建库不经过这段，所以对全新环境是空操作。
-- ------------------------------------------------------------------------------------
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND COLUMN_NAME = 'retry_count') = 0,
    'ALTER TABLE `bc_report_job` ADD COLUMN `retry_count` int NOT NULL DEFAULT 0 COMMENT ''已重试次数'' AFTER `total_rows`',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND COLUMN_NAME = 'progress') = 0,
    'ALTER TABLE `bc_report_job` ADD COLUMN `progress` varchar(2048) DEFAULT NULL COMMENT ''分片进度 JSON'' AFTER `shard_total`',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND COLUMN_NAME = 'params_hash') = 0,
    'ALTER TABLE `bc_report_job` ADD COLUMN `params_hash` char(64) DEFAULT NULL COMMENT ''查询参数 SHA-256'' AFTER `progress`',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND COLUMN_NAME = 'request_user_id') = 0,
    'ALTER TABLE `bc_report_job` ADD COLUMN `request_user_id` bigint NOT NULL DEFAULT 0 COMMENT ''发起人用户编号'' AFTER `params_hash`',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ------------------------------------------------------------------------------------
-- 3) 索引补建（同样走判存在，老库升级时也收敛）
-- ------------------------------------------------------------------------------------
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND INDEX_NAME = 'idx_tenant_user_create') = 0,
    'ALTER TABLE `bc_report_job` ADD KEY `idx_tenant_user_create` (`tenant_id`, `request_user_id`, `create_time`) USING BTREE',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bc_report_job'
                 AND INDEX_NAME = 'idx_type_hash') = 0,
    'ALTER TABLE `bc_report_job` ADD KEY `idx_type_hash` (`report_type`, `params_hash`) USING BTREE',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
