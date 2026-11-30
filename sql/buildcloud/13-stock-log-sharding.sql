-- =====================================================================================
-- 筑云 BuildCloud · 库存流水分库分表建表脚本（plan-w6 Phase 2，spec v1.2 §6.3 / D18）
--
-- 逻辑表：bc_stock_log
-- 物理拓扑：4 个逻辑库 pm_log_0..3 × 每库 8 张表 bc_stock_log_0..7 = 32 个分片
--           4 个「逻辑库」在本地以**单机 MySQL 多 schema** 模拟（D18：16G 本机资源约束），
--           路由/归并/TCC 等 ShardingSphere 行为与真实多库一致，只是物理上落在同一实例。
-- 分片键：project_id（spec §6.3）
-- 路由算法：库 = project_id % 4，表 = (project_id / 4) % 8（整除，见 docs/architecture/design-sharding.md）
--
-- 依据：
--   - spec v1.2 §6.3（分库分表全文）、D18（单机多 schema 模拟）；
--   - sql/buildcloud/07-material.sql 第 7 节（bc_stock_log 单表定义，字段/索引**必须与此处完全一致**）；
--   - AGENTS §4（BaseDO 六字段）、R-8（DO extends TenantBaseDO）。
--
-- ========== 一、为什么用 32 条显式 CREATE TABLE，而不是 PREPARE 动态 SQL ==========
--   1. **可审查**：分片 DDL 是「结构事实」，面试/评审时能一眼看到 32 张表都在；
--      PREPARE 循环把 32 条压成 8 行代码，出问题时（某库没建上）看不出来；
--   2. **可幂等**：`CREATE TABLE IF NOT EXISTS` 是 DDL 级幂等。sql/buildcloud 下所有脚本都遵守
--      「可重复执行」约定（README「可重复执行保证」），显式写法与其余脚本口径一致；
--   3. **运维友好**：DBA 想单独补建 pm_log_2 的 3 号表时，直接复制那一段即可；
--      PREPARE 需要构造循环变量，且 MySQL 8 的 PREPARE 作用域限制在存储过程/会话内，容器里执行更绕。
--   代价：文件长（约 1100 行机械重复）。这是**一次写清、长期不用改**的脚本，长度可以接受。
--
-- ========== 二、为什么 id 是 `bigint NOT NULL` 而不是 `AUTO_INCREMENT` ==========
--   分片后 32 张表各自自增 → id 会重复（pm_log_0.bc_stock_log_0 的 1 号 与 pm_log_1.bc_stock_log_1 的 1 号
--   是两个不同实体）。因此 id 由应用层 **MyBatis-Plus ASSIGN_ID（雪花算法）** 填充：
--     - 全局唯一（workerId + 时间戳 + 序列）；
--     - 趋势递增（雪花高位是时间戳），B+ 树顺序写、不页分裂；
--     - 不依赖任何中心化发号器（比 Redis INCR / 数据库号段少一个可用性依赖）。
--   **注意**：`NOT NULL` 且无默认值——少写一个 id 会立刻报 1364 而不是静默插入 0。
--   老单表 `ruoyi-vue-pro.bc_stock_log` 仍是 AUTO_INCREMENT（迁移脚本 14 显式带 id 插入，不冲突）。
--
-- ========== 三、为什么索引是 idx_project_create / idx_project_biz（都带分片键打头） ==========
--   分片后「跨分片二级索引」不存在了：每个二级索引只在**自己的分片内**有效。
--   所以所有索引都必须以 project_id 打头，否则「按 material_id 查」会退化成广播 32 片（spec §6.3 明确拒绝，
--   见 StockLogShardingGuard 与 design-sharding.md「跨片查询的取舍」）。
--   这两个索引与单表版本（07-material.sql 第 7 节）逐字一致，迁移后不需要重建索引。
--
-- ========== 四、执行方式（Windows + PowerShell，lessons L1-1b / L2-10） ==========
--   docker cp sql/buildcloud/13-stock-log-sharding.sql bc-mysql:/tmp/13.sql
--   docker exec bc-mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 \
--       -D ruoyi-vue-pro < /tmp/13.sql'
--   ⚠️ 脚本内每条 CREATE 都带库名前缀（pm_log_N.bc_stock_log_M），故 `-D` 用哪个库都无所谓；
--   ⚠️ PowerShell 不支持 `<` 重定向，重定向必须放进容器内 shell；
--   ⚠️ 必须带 --default-character-set=utf8mb4，否则中文注释双重编码（L2-10）。
--
-- 可重复执行：全部 CREATE TABLE IF NOT EXISTS，无 DROP、无数据变更。
-- =====================================================================================


-- =====================================================================================
-- 库 pm_log_0（project_id % 4 == 0；表号 (project_id / 4) % 8 == 0..7）
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_0`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_0，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_1`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_1，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_2`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_2，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_3`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_3，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_4`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_4，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_5`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_5，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_6`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_6，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_0`.`bc_stock_log_7`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_0.bc_stock_log_7，按 project_id 哈希）';


-- =====================================================================================
-- 库 pm_log_1（project_id % 4 == 1；表号 (project_id / 4) % 8 == 0..7）
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_0`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_0，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_1`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_1，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_2`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_2，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_3`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_3，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_4`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_4，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_5`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_5，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_6`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_6，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_1`.`bc_stock_log_7`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_1.bc_stock_log_7，按 project_id 哈希）';


-- =====================================================================================
-- 库 pm_log_2（project_id % 4 == 2；表号 (project_id / 4) % 8 == 0..7）
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_0`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_0，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_1`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_1，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_2`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_2，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_3`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_3，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_4`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_4，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_5`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_5，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_6`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_6，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_2`.`bc_stock_log_7`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_2.bc_stock_log_7，按 project_id 哈希）';


-- =====================================================================================
-- 库 pm_log_3（project_id % 4 == 3；表号 (project_id / 4) % 8 == 0..7）
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_0`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_0，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_1`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_1，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_2`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_2，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_3`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_3，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_4`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_4，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_5`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_5，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_6`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_6，按 project_id 哈希）';

CREATE TABLE IF NOT EXISTS `pm_log_3`.`bc_stock_log_7`
(
    `id`            bigint         NOT NULL COMMENT '流水编号（主键；应用层 ASSIGN_ID 雪花 ID，分片后不可用自增）',
    `project_id`    bigint         NOT NULL COMMENT '所属项目（bc_project.id，**分片键**：库=project_id%4，表=(project_id/4)%8）',
    `material_id`   bigint         NOT NULL COMMENT '物料（bc_material.id）',
    `biz_type`      tinyint        NOT NULL COMMENT '业务类型：1-入库 2-申领扣减 3-退回 4-冲正',
    `biz_no`        varchar(64)    DEFAULT NULL COMMENT '业务单号（入库单号/申领单号 req_no，幂等与追溯用）',
    `quantity`      decimal(18, 4) NOT NULL COMMENT '变动数量（**正负号表示增减**：入库/退回/冲正为正，申领扣减为负）',
    `balance_after` decimal(18, 4) NOT NULL DEFAULT 0.0000 COMMENT '变动后余额（逐笔快照，用于对账与断点续算）',
    `remark`        varchar(500)   DEFAULT NULL COMMENT '备注',
    `tenant_id`     bigint         NOT NULL DEFAULT 0 COMMENT '租户编号',
    `creator`       varchar(64)    DEFAULT '' COMMENT '创建者',
    `create_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（同时是流水时间序）',
    `updater`       varchar(64)    DEFAULT '' COMMENT '更新者',
    `update_time`   datetime       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       bit(1)         NOT NULL DEFAULT b'0' COMMENT '是否删除',
    PRIMARY KEY (`id`) USING BTREE,
    KEY `idx_project_create` (`project_id`, `create_time`) USING BTREE,
    KEY `idx_project_biz` (`project_id`, `biz_no`) USING BTREE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '库存流水（分片 pm_log_3.bc_stock_log_7，按 project_id 哈希）';


-- =====================================================================================
-- 自检：执行完应输出 32 行（4 库 × 8 表）
--   SELECT table_schema, COUNT(*) FROM information_schema.tables
--    WHERE table_schema LIKE 'pm_log_%' GROUP BY table_schema;
-- =====================================================================================
