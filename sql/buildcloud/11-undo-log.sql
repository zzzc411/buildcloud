-- =====================================================================================
-- 筑云 BuildCloud · Seata AT 模式 undo_log 建表脚本（plan-w6 Phase 1）
-- 表：undo_log（**框架表，不是业务表**，无 bc_ 前缀，字段与 Seata 官方 DDL 严格一致）
-- 依据：spec v1.2 §6.4「分布式事务（Seata AT）：集成 Seata AT，演示 undo_log 与回滚」
--       + Apache Seata 官网《AT 模式》/ seata 源码 script/client/at/db/mysql.sql
--
-- 可重复执行：CREATE TABLE IF NOT EXISTS，不含 DROP；索引内联在建表语句里。
-- 执行：
--   docker cp sql/buildcloud/11-undo-log.sql bc-mysql:/tmp/11-undo-log.sql
--   docker exec bc-mysql bash -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 \
--       -D ruoyi-vue-pro < /tmp/11-undo-log.sql'
--   ⚠️ PowerShell 不支持 `<` 重定向，重定向必须放进容器内 shell（lessons-learned L1-1b）；
--   ⚠️ 必须带 --default-character-set=utf8mb4（lessons-learned L2-10）。
--
-- ========== 一、为什么本项目现在**只建一张** undo_log ==========
--   Seata 的 undo_log 的粒度是「**数据源 / 物理库**」，不是「服务」：
--   RM（Resource Manager）在**每一个参与 AT 的数据源的本地事务**里写一行 undo_log
--   （与业务 SQL 在同一个本地事务内），回滚时按 branch_id 反查。
--   本项目 W6 之前的所有自研服务（buildcloud-material-server / buildcloud-project-server）
--   共用同一个物理库 `ruoyi-vue-pro`（两个服务的 application-local.yaml 都指向它），
--   因此**一张 undo_log 同时服务两个服务**，不需要各建一张。
--
--   ⚠️ 若将来真分库（如 W6 Phase 2 的 pm_log_0..3，或 material/project 各拆独立库）：
--      **每一个参与全局事务的物理库都必须有一张 undo_log**，且 DDL 完全一致。
--      漏建的后果很隐蔽——不是启动报错，而是**该库的本地事务一提交就抛**
--      `Table 'xxx.undo_log' doesn't exist`，表现为「服务 A 好好的、服务 B 每次都失败」。
--      判据：`SELECT DISTINCT` 出所有被 `seata: true` 代理的数据源的 jdbc url，库名去重，
--      每个库名都要能 `SHOW TABLES LIKE 'undo_log'` 查到。
--
-- ========== 二、字段逐个说明（为什么要长这样） ==========
--   branch_id    ：一阶段（本地事务）注册到 TC 的分支 ID，二阶段回滚按它定位镜像。
--                  bigint，**不是自增主键**——它与 xid 组成的唯一键才是逻辑主键。
--   xid          ：全局事务 ID（TC 生成，形如 `127.0.0.1:8091:7123456789012345`），
--                  同一全局事务的所有分支 xid 相同。
--   context      ：回滚时还原的业务上下文（序列化后的字符串，如加锁/校验信息）。
--   rollback_info：**前镜像 + 后镜像**（beforeImage / afterImage，JSON 序列化）。
--                  这是 AT 能自动回滚的核心：Seata 在一阶段拦截业务 SQL 时，
--                  额外查出「改之前这一行长什么样」和「改之后这一行长什么样」，
--                  回滚时用后镜像做条件（乐观校验）+ 前镜像还原。
--   log_status   ：0 正常（可回滚）/ 1 防御性置位（**全局锁已释放、不保证能回滚**），
--                  二阶段提交时置 1 再异步删除，回滚时必须是 0 才允许反查。
--   log_created / log_modified：二阶段清理与「undo_log 膨胀」排障的时间依据。
--
-- ========== 三、唯一键 uk_undo_log(xid, branch_id) 与 delete 不加逻辑删除 ==========
--   本表由 Seata 直接以原生 JDBC 读写（不经过 MyBatis-Plus），
--   所以①**不能**有 deleted 列、②**不能**套用基座的逻辑删除/多租户插件：
--   它不是自研业务表，不受 AGENTS R-8（DO extends TenantBaseDO）约束，
--   本项目也**没有为它建 DO**（见 design-seata.md「为什么 undo_log 没有 DO」）。
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `undo_log`
(
    `branch_id`     bigint       NOT NULL COMMENT '分支事务 ID（一阶段注册到 TC 的分支标识）',
    `xid`           varchar(128) NOT NULL COMMENT '全局事务 ID（TC 生成，同一全局事务的所有分支相同）',
    `context`       varchar(128) NOT NULL COMMENT '回滚时还原的业务上下文（序列化字符串）',
    `rollback_info` longblob     NOT NULL COMMENT '前镜像 + 后镜像（JSON 序列化），回滚的依据',
    `log_status`    int          NOT NULL COMMENT '状态：0-正常 1-防御性置位（全局锁已释放、不保证可回滚）',
    `log_created`   datetime(6)  NOT NULL COMMENT '创建时间（二阶段清理与膨胀排障依据）',
    `log_modified`  datetime(6)  NOT NULL COMMENT '修改时间',
    PRIMARY KEY (`branch_id`),
    UNIQUE KEY `ux_undo_log` (`xid`, `branch_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='Seata AT 模式 undo_log（框架表，每个参与 AT 的物理库各一张）';
