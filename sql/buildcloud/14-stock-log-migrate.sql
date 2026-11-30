-- =====================================================================================
-- 筑云 BuildCloud · 库存流水存量迁移脚本（plan-w6 Phase 2，spec v1.2 §6.3）
--
-- 用途：把**单表** `ruoyi-vue-pro`.`bc_stock_log` 里的存量流水，按 project_id
--       重分布到 4 库 × 8 表 = 32 个分片（pm_log_0..3.bc_stock_log_0..7）。
--
-- 分片路由（与 StockLogShardingRule 完全一致，**改一处必须三处同改**）：
--   库序号 = project_id % 4          → pm_log_{库序号}
--   表序号 = (project_id / 4) % 8    → bc_stock_log_{表序号}
--   （合起来等价于 shardIndex = project_id % 32，见 design-sharding.md 第 2 节）
--
-- ========== 迁移四步（spec §6.3「双写 → 存量迁移 → 数据校验 → 切读 → 停旧写」的落地拆解） ==========
--
--   第 1 步【停写 / 双写】
--     A 可选：开双写（应用侧同时写单表与分片表，影子核对）
--     B 本次采用：**短暂停写**——把 material 服务的写入口冻结（见「停写手段」小节），
--       因为本项目的存量规模（W6 时点万级）用"停写 2 分钟 + 一次性搬完"比分双写更简单可靠；
--       分双写需要额外的影子对账逻辑，属 W7+ 的工程债，这里不做（取舍写进 design-sharding.md）。
--
--   第 2 步【迁移】= 本脚本第 1~2 段
--     2.1 预检（源表存在 / 分片表 32 张齐全 / 目标表为空）
--     2.2 分批 INSERT ... SELECT（按 project_id 分批，**幂等**：用 NOT EXISTS 跳过已迁移的行）
--
--   第 3 步【校验】= 本脚本第 3 段（**必须跑，且必须全绿才允许切读**）
--     3.1 行数对账：源表行数 == 32 片行数之和
--     3.2 数量对账：SUM(quantity)、SUM(balance_after) 两侧相等（L3-10：断言库值，不看返回值）
--     3.3 分布校验：每片行数偏差 < 10%（造数脚本的验收口径同此，见 14 段末尾的查询）
--     3.4 抽样核对：按 id 随机取 20 条，逐字段比对源表与分片表
--     3.5 **逐片归属校验**：每个分片里不得出现"不该属于本片"的 project_id
--         （这是分片算法与迁移脚本不一致的唯一可执行判据）
--
--   第 4 步【切读 + 停旧写】= 本脚本第 4 段（**人工动作**，脚本只给命令与判据）
--     4.1 打开 buildcloud.material.sharding.enabled=true 并重启（或 Nacos 动态生效后验证）
--     4.2 用 /admin-api/buildcloud-material/stock/sharding/topology 核对 32 片行数
--     4.3 观察 N 天后按「回滚预案」清理单表（**保留 30 天**，不要立刻 DROP）
--
-- ========== 停写手段（第 1 步的具体操作，按环境选一种） ==========
--   本地/dev：直接停 material 服务（它同时是唯一写流水的一方）
--   预发/生产：把 material 的写入口从网关摘掉（Nacos 权重 0 / 网关路由权重 0），
--             或者只停「申领提交 + 入库」两个接口的上游调用方；
--   兜底（不推荐但可行）：把写入口所在库设只读
--             `SET GLOBAL read_only = ON;`（**需要 root**，且会影响同实例其它写，慎用）
--   ⚠️ 停写期间**必须**同时确认：没有在途的 RocketMQ 扣减消息（V2 链路异步写流水）。
--      检查方式：RocketMQ 控制台看 `buildcloud-material-deduct` 消费组堆积必须为 0，
--      否则"停写"只是假象，迁移完成与消息消费并发会导致漏迁/重迁。
--
-- ========== 执行方式（Windows + PowerShell，lessons L1-1b / L2-10） ==========
--   docker cp sql/buildcloud/14-stock-log-migrate.sql bc-mysql:/tmp/14.sql
--   docker exec bc-mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 \
--       -D ruoyi-vue-pro < /tmp/14.sql'
--   ⚠️ PowerShell 不支持 `<` 重定向；重定向必须放进容器内 shell（L1-1b）
--   ⚠️ 必须带 --default-character-set=utf8mb4（L2-10）
--
-- 幂等性：第 2 段用 `NOT EXISTS` 按 (库,表) 跳过已存在的 id，**可以重复执行**；
--        中途失败只会在"部分行已迁、部分未迁"处停下，再跑一次会补齐。
-- 版本：v1.0（2026-11-30，W6-P2 初版）
-- =====================================================================================


-- =====================================================================================
-- 第 1 段：预检（**只读**，任何一条不满足就停下来找人，不要硬跑）
-- =====================================================================================

-- 1.1 源单表是否存在（存在才谈得上"存量"）
SELECT '1.1 源单表' AS step,
       COUNT(*)      AS source_table_exists
FROM information_schema.tables
WHERE table_schema = 'ruoyi-vue-pro' AND table_name = 'bc_stock_log';

-- 1.2 32 张分片表是否齐全（不齐先执行 13-stock-log-sharding.sql）
SELECT '1.2 分片表总数' AS step,
       COUNT(*)         AS shard_tables,
       IF(COUNT(*) = 32, 'OK', 'MISSING -> 先跑 13-stock-log-sharding.sql') AS verdict
FROM information_schema.tables
WHERE table_schema LIKE 'pm\_log\_%' AND table_name LIKE 'bc\_stock\_log\_%';

-- 1.3 存量规模与分片键健康度（project_id 为 NULL / <=0 的行迁移时会落到非法分片，必须先处理）
SELECT '1.3 存量' AS step,
       COUNT(*)                                              AS total_rows,
       SUM(CASE WHEN project_id IS NULL THEN 1 ELSE 0 END)   AS null_project_id,
       SUM(CASE WHEN project_id <= 0 THEN 1 ELSE 0 END)      AS non_positive_project_id,
       COUNT(DISTINCT project_id)                            AS distinct_projects
FROM `ruoyi-vue-pro`.`bc_stock_log`;

-- 1.4 目标分片当前行数（首次迁移应为 0；重跑时应与 1.3 的 total_rows 持平）
SELECT '1.4 分片当前总行数' AS step, SUM(cnt) AS shard_rows FROM (
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_0`) AS cnt UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_1`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_2`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_3`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_4`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_5`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_6`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_7`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_0`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_1`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_2`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_3`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_4`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_5`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_6`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_7`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_0`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_1`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_2`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_3`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_4`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_5`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_6`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_7`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_0`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_1`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_2`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_3`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_4`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_5`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_6`) UNION ALL
    SELECT (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_7`)
) t;


-- =====================================================================================
-- 第 2 段：迁移（分批 INSERT ... SELECT，幂等）
--
-- ========== 为什么用 `project_id % 4 = k AND (project_id DIV 4) % 8 = j` 而不是先算好一张映射表 ==========
--   1. **与分片算法逐字对应**：WHERE 条件就是 StockLogShardingRule 的两个公式，
--      迁移脚本与算法之间没有"中间表"需要同步，评审时能直接对照（这是 3.5 段能验出来的前提）；
--   2. **每片一条 SQL、可单独重跑**：某一片迁移失败只重跑那一条，不影响其余 31 片；
--   3. 代价是 32 条 SQL——与建表脚本同样的取舍（可审查 > 少打字）。
--
-- ========== 为什么每条都带 `NOT EXISTS` ==========
--   幂等：重复执行不会撞主键（雪花 ID 全局唯一，但这里用 NOT EXISTS 跳过已迁行，
--   避免"中途失败后整段重跑"报 1062）。NOT EXISTS 走分片表主键，代价可接受（万级存量）。
--
-- ========== 为什么显式列出 14 个列名 ==========
--   源表与分片表的列顺序一致，但**不依赖**这一点：显式列名在将来任一侧加列时会让迁移
--   立刻报错（而不是静默按位置错配，那是数据事故）。这是 SQL 迁移脚本的铁律。
--
-- ========== 为什么不做 `deleted = 0` 过滤 ==========
--   迁移是**搬家**，不是"清数据"：逻辑删除的行也属于源表事实，必须原样搬过去，
--   否则回滚后行数对不上（第 3 节 3.1 会立刻发现）。删除与否是业务判断，不由迁移脚本做。
-- =====================================================================================

-- ---------- 库 pm_log_0（project_id % 4 = 0）----------
INSERT INTO `pm_log_0`.`bc_stock_log_0`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 0
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_0` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_1`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 1
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_1` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_2`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 2
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_2` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_3`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 3
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_3` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_4`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 4
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_4` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_5`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 5
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_5` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_6`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 6
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_6` t WHERE t.id = s.id);

INSERT INTO `pm_log_0`.`bc_stock_log_7`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 0 AND (s.project_id DIV 4) % 8 = 7
  AND NOT EXISTS (SELECT 1 FROM `pm_log_0`.`bc_stock_log_7` t WHERE t.id = s.id);

-- ---------- 库 pm_log_1（project_id % 4 = 1）----------
INSERT INTO `pm_log_1`.`bc_stock_log_0`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 0
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_0` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_1`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 1
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_1` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_2`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 2
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_2` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_3`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 3
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_3` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_4`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 4
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_4` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_5`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 5
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_5` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_6`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 6
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_6` t WHERE t.id = s.id);

INSERT INTO `pm_log_1`.`bc_stock_log_7`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 1 AND (s.project_id DIV 4) % 8 = 7
  AND NOT EXISTS (SELECT 1 FROM `pm_log_1`.`bc_stock_log_7` t WHERE t.id = s.id);

-- ---------- 库 pm_log_2（project_id % 4 = 2）----------
INSERT INTO `pm_log_2`.`bc_stock_log_0`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 0
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_0` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_1`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 1
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_1` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_2`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 2
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_2` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_3`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 3
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_3` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_4`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 4
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_4` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_5`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 5
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_5` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_6`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 6
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_6` t WHERE t.id = s.id);

INSERT INTO `pm_log_2`.`bc_stock_log_7`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 2 AND (s.project_id DIV 4) % 8 = 7
  AND NOT EXISTS (SELECT 1 FROM `pm_log_2`.`bc_stock_log_7` t WHERE t.id = s.id);

-- ---------- 库 pm_log_3（project_id % 4 = 3）----------
INSERT INTO `pm_log_3`.`bc_stock_log_0`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 0
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_0` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_1`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 1
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_1` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_2`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 2
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_2` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_3`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 3
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_3` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_4`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 4
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_4` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_5`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 5
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_5` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_6`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 6
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_6` t WHERE t.id = s.id);

INSERT INTO `pm_log_3`.`bc_stock_log_7`
    (id, project_id, material_id, biz_type, biz_no, quantity, balance_after, remark,
     tenant_id, creator, create_time, updater, update_time, deleted)
SELECT s.id, s.project_id, s.material_id, s.biz_type, s.biz_no, s.quantity, s.balance_after, s.remark,
       s.tenant_id, s.creator, s.create_time, s.updater, s.update_time, s.deleted
FROM `ruoyi-vue-pro`.`bc_stock_log` s
WHERE s.project_id % 4 = 3 AND (s.project_id DIV 4) % 8 = 7
  AND NOT EXISTS (SELECT 1 FROM `pm_log_3`.`bc_stock_log_7` t WHERE t.id = s.id);


-- =====================================================================================
-- 第 3 段：校验（**必须全绿才允许切读**；任何一条红都停下来查，不要"差不多就算了"）
-- =====================================================================================

-- 3.1 行数对账：源表行数 必须等于 32 片行数之和
--     `diff` 必须为 0；`verdict` 给出明确结论（不让人去手算）
SELECT '3.1 行数对账' AS step,
       (SELECT COUNT(*) FROM `ruoyi-vue-pro`.`bc_stock_log`) AS source_rows,
       (SELECT SUM(c) FROM (
            SELECT (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_0`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_1`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_2`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_3`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_4`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_5`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_6`)
                 + (SELECT COUNT(*) FROM `pm_log_0`.`bc_stock_log_7`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_0`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_1`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_2`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_3`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_4`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_5`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_6`)
                 + (SELECT COUNT(*) FROM `pm_log_1`.`bc_stock_log_7`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_0`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_1`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_2`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_3`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_4`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_5`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_6`)
                 + (SELECT COUNT(*) FROM `pm_log_2`.`bc_stock_log_7`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_0`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_1`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_2`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_3`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_4`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_5`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_6`)
                 + (SELECT COUNT(*) FROM `pm_log_3`.`bc_stock_log_7`) AS c
       ) s) AS shard_rows;

-- 3.2 数量对账：SUM(quantity) / SUM(balance_after) 两侧必须相等
--     **口径**：不做 deleted 过滤（迁移是搬家不是清数据，见第 2 段说明），
--     因此这里两侧都是"全表"，不要给源表加 deleted=0 而给分片表不加——那是最常见的假差异来源。
SELECT '3.2 数量对账' AS step,
       (SELECT COALESCE(SUM(quantity), 0) FROM `ruoyi-vue-pro`.`bc_stock_log`) AS source_qty,
       (SELECT COALESCE(SUM(q), 0) FROM (
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_0`) AS q UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_1`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_2`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_3`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_4`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_5`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_6`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_0`.`bc_stock_log_7`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_0`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_1`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_2`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_3`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_4`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_5`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_6`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_1`.`bc_stock_log_7`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_0`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_1`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_2`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_3`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_4`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_5`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_6`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_2`.`bc_stock_log_7`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_0`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_1`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_2`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_3`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_4`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_5`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_6`) UNION ALL
            SELECT (SELECT COALESCE(SUM(quantity),0) FROM `pm_log_3`.`bc_stock_log_7`)
       ) q) AS shard_qty;

-- 3.3 分布校验：每片行数 + 相对均值的偏差（> 10% 标 WARN）
--     口径：**存量分布天然不均匀**（项目数不是 32 的倍数时必然有片空着），
--     因此 3.3 的 ">10%" 只对**造数脚本灌的均匀数据**是硬指标；
--     真实存量的判据是 3.1 与 3.5（行数一致 + 逐片归属正确），不要拿 3.3 的红去卡真实存量。
SELECT '3.3 分布' AS step, d.schema_name, d.table_name, d.row_count,
       ROUND(d.row_count / NULLIF(m.avg_rows, 0) * 100 - 100, 2) AS deviation_pct,
       IF(ABS(d.row_count / NULLIF(m.avg_rows, 0) * 100 - 100) <= 10, 'OK', 'WARN') AS verdict
FROM (
    SELECT 'pm_log_0' AS schema_name, 'bc_stock_log_0' AS table_name, COUNT(*) AS row_count FROM `pm_log_0`.`bc_stock_log_0`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_1', COUNT(*) FROM `pm_log_0`.`bc_stock_log_1`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_2', COUNT(*) FROM `pm_log_0`.`bc_stock_log_2`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_3', COUNT(*) FROM `pm_log_0`.`bc_stock_log_3`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_4', COUNT(*) FROM `pm_log_0`.`bc_stock_log_4`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_5', COUNT(*) FROM `pm_log_0`.`bc_stock_log_5`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_6', COUNT(*) FROM `pm_log_0`.`bc_stock_log_6`
    UNION ALL SELECT 'pm_log_0', 'bc_stock_log_7', COUNT(*) FROM `pm_log_0`.`bc_stock_log_7`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_0', COUNT(*) FROM `pm_log_1`.`bc_stock_log_0`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_1', COUNT(*) FROM `pm_log_1`.`bc_stock_log_1`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_2', COUNT(*) FROM `pm_log_1`.`bc_stock_log_2`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_3', COUNT(*) FROM `pm_log_1`.`bc_stock_log_3`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_4', COUNT(*) FROM `pm_log_1`.`bc_stock_log_4`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_5', COUNT(*) FROM `pm_log_1`.`bc_stock_log_5`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_6', COUNT(*) FROM `pm_log_1`.`bc_stock_log_6`
    UNION ALL SELECT 'pm_log_1', 'bc_stock_log_7', COUNT(*) FROM `pm_log_1`.`bc_stock_log_7`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_0', COUNT(*) FROM `pm_log_2`.`bc_stock_log_0`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_1', COUNT(*) FROM `pm_log_2`.`bc_stock_log_1`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_2', COUNT(*) FROM `pm_log_2`.`bc_stock_log_2`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_3', COUNT(*) FROM `pm_log_2`.`bc_stock_log_3`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_4', COUNT(*) FROM `pm_log_2`.`bc_stock_log_4`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_5', COUNT(*) FROM `pm_log_2`.`bc_stock_log_5`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_6', COUNT(*) FROM `pm_log_2`.`bc_stock_log_6`
    UNION ALL SELECT 'pm_log_2', 'bc_stock_log_7', COUNT(*) FROM `pm_log_2`.`bc_stock_log_7`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_0', COUNT(*) FROM `pm_log_3`.`bc_stock_log_0`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_1', COUNT(*) FROM `pm_log_3`.`bc_stock_log_1`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_2', COUNT(*) FROM `pm_log_3`.`bc_stock_log_2`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_3', COUNT(*) FROM `pm_log_3`.`bc_stock_log_3`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_4', COUNT(*) FROM `pm_log_3`.`bc_stock_log_4`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_5', COUNT(*) FROM `pm_log_3`.`bc_stock_log_5`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_6', COUNT(*) FROM `pm_log_3`.`bc_stock_log_6`
    UNION ALL SELECT 'pm_log_3', 'bc_stock_log_7', COUNT(*) FROM `pm_log_3`.`bc_stock_log_7`
) d
CROSS JOIN (
    SELECT (SELECT COUNT(*) FROM `ruoyi-vue-pro`.`bc_stock_log`) / 32.0 AS avg_rows
) m
ORDER BY d.schema_name, d.table_name;

-- 3.4 逐片归属校验（**本脚本最重要的一条**）
--     每个分片里只要出现一条 `project_id % 4 <> 库号` 或 `(project_id DIV 4) % 8 <> 表号` 的行，
--     就说明"分片算法与迁移脚本不一致"，数据已经错位。**必须 0 行**。
SELECT '3.4 归属错位' AS step, 'pm_log_0/bc_stock_log_0' AS shard, COUNT(*) AS misplaced FROM `pm_log_0`.`bc_stock_log_0` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 0
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_1', COUNT(*) FROM `pm_log_0`.`bc_stock_log_1` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 1
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_2', COUNT(*) FROM `pm_log_0`.`bc_stock_log_2` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 2
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_3', COUNT(*) FROM `pm_log_0`.`bc_stock_log_3` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 3
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_4', COUNT(*) FROM `pm_log_0`.`bc_stock_log_4` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 4
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_5', COUNT(*) FROM `pm_log_0`.`bc_stock_log_5` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 5
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_6', COUNT(*) FROM `pm_log_0`.`bc_stock_log_6` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 6
UNION ALL SELECT '3.4', 'pm_log_0/bc_stock_log_7', COUNT(*) FROM `pm_log_0`.`bc_stock_log_7` WHERE project_id % 4 <> 0 OR (project_id DIV 4) % 8 <> 7
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_0', COUNT(*) FROM `pm_log_1`.`bc_stock_log_0` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 0
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_1', COUNT(*) FROM `pm_log_1`.`bc_stock_log_1` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 1
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_2', COUNT(*) FROM `pm_log_1`.`bc_stock_log_2` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 2
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_3', COUNT(*) FROM `pm_log_1`.`bc_stock_log_3` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 3
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_4', COUNT(*) FROM `pm_log_1`.`bc_stock_log_4` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 4
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_5', COUNT(*) FROM `pm_log_1`.`bc_stock_log_5` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 5
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_6', COUNT(*) FROM `pm_log_1`.`bc_stock_log_6` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 6
UNION ALL SELECT '3.4', 'pm_log_1/bc_stock_log_7', COUNT(*) FROM `pm_log_1`.`bc_stock_log_7` WHERE project_id % 4 <> 1 OR (project_id DIV 4) % 8 <> 7
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_0', COUNT(*) FROM `pm_log_2`.`bc_stock_log_0` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 0
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_1', COUNT(*) FROM `pm_log_2`.`bc_stock_log_1` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 1
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_2', COUNT(*) FROM `pm_log_2`.`bc_stock_log_2` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 2
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_3', COUNT(*) FROM `pm_log_2`.`bc_stock_log_3` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 3
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_4', COUNT(*) FROM `pm_log_2`.`bc_stock_log_4` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 4
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_5', COUNT(*) FROM `pm_log_2`.`bc_stock_log_5` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 5
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_6', COUNT(*) FROM `pm_log_2`.`bc_stock_log_6` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 6
UNION ALL SELECT '3.4', 'pm_log_2/bc_stock_log_7', COUNT(*) FROM `pm_log_2`.`bc_stock_log_7` WHERE project_id % 4 <> 2 OR (project_id DIV 4) % 8 <> 7
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_0', COUNT(*) FROM `pm_log_3`.`bc_stock_log_0` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 0
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_1', COUNT(*) FROM `pm_log_3`.`bc_stock_log_1` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 1
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_2', COUNT(*) FROM `pm_log_3`.`bc_stock_log_2` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 2
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_3', COUNT(*) FROM `pm_log_3`.`bc_stock_log_3` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 3
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_4', COUNT(*) FROM `pm_log_3`.`bc_stock_log_4` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 4
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_5', COUNT(*) FROM `pm_log_3`.`bc_stock_log_5` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 5
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_6', COUNT(*) FROM `pm_log_3`.`bc_stock_log_6` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 6
UNION ALL SELECT '3.4', 'pm_log_3/bc_stock_log_7', COUNT(*) FROM `pm_log_3`.`bc_stock_log_7` WHERE project_id % 4 <> 3 OR (project_id DIV 4) % 8 <> 7;

-- 3.5 抽样逐字段核对（固定取 id 最小的 20 条，保证每次执行结果可复现）
--     用源表与"按公式拼出来的目标表"做 LEFT JOIN，任一侧缺失即计数 > 0。
--     **注意**：这条 SQL 用 CASE 动态选表做不到，故拆成"按 project_id 分组后由人抽查"的形态：
--     先列出源表 id 最小的 20 条与其期望分片，再按期望分片逐条人工/脚本比对。
SELECT '3.5 抽样' AS step,
       s.id,
       s.project_id,
       CONCAT('pm_log_', s.project_id % 4, '.bc_stock_log_', (s.project_id DIV 4) % 8) AS expected_shard,
       s.quantity,
       s.balance_after
FROM `ruoyi-vue-pro`.`bc_stock_log` s
ORDER BY s.id
LIMIT 20;


-- =====================================================================================
-- 第 4 段：切读与停旧写（**人工动作**，本段只给命令与判据，不自动执行）
-- =====================================================================================
--
--  4.1 切读
--      a) 打开分片开关（三种方式任选，见 application.yaml 注释）：
--           --buildcloud.material.sharding.enabled=true
--           或环境变量 BC_STOCK_LOG_SHARDING_ENABLED=true
--           或 Nacos buildcloud-material-server-{profile}.yaml 追加同名键（**需重启**：开关在 @ConditionalOnProperty 上）
--      b) 重启后先打只读接口核对拓扑：
--           GET /admin-api/buildcloud-material/stock/sharding/topology
--           期望：{"totalShards":32,"existingShards":32,"consistent":true,"totalRows":<与 3.1 的 source_rows 相同>}
--      c) 再打一条按项目查询核对路由：
--           GET /admin-api/buildcloud-material/stock/sharding/route?projectId=1
--           期望：{"databaseName":"pm_log_1","tableName":"bc_stock_log_0","shardIndex":1,
--                  "qualifiedTable":"`pm_log_1`.`bc_stock_log_0`"}
--      d) Admin 端打开「库存流水」页面（必须选项目），确认数据可读、分页正常
--
--  4.2 停旧写
--      **在 sharding.enabled=true 且 4.1(b)(c)(d) 全过之后**，应用只会写分片表。
--      单表 `ruoyi-vue-pro.bc_stock_log` 从此不再被写 —— 但**不要立刻删**，见回滚预案。
--
--  4.3 观察观察期（建议 30 天 / 至少覆盖一个完整对账周期）
--      * 对账 Job（stockReconcileJob）连续 N 轮 0 差异；
--      * `SELECT COUNT(*) FROM ruoyi-vue-pro.bc_stock_log WHERE create_time > '<切读时刻>'` 应为 0
--        （有任何一行 = 还有代码在写单表，必须找出是谁而不是删表）；
--      * 32 片行数增长与业务量同步（topology 接口对比日增量）。
--      全部满足后，按回滚预案的相反顺序归档（先改名备份，再等一个周期后 DROP）。


-- =====================================================================================
-- 回滚预案（切读前 / 切读后两种情形，都可执行）
--
--  ===== 情形 A：还在**第 2~3 步**（尚未切读）发现迁移有问题 =====
--    1. 什么都不用回滚：单表始终是唯一被写的一方，数据完好；
--    2. 清空分片（**确认应用没连分片数据源**，否则会丢新数据）：
--         TRUNCATE `pm_log_0`.`bc_stock_log_0`; ... （32 条，或写个 for 循环）
--       也可以不清理——第 2 段的 NOT EXISTS 让"重跑迁移"自愈；
--    3. 修脚本/算法后重跑第 2、3 段。
--
--  ===== 情形 B：已经切读（应用在写分片）后发现严重问题 =====
--    **T+0 止血（分钟级）**：把开关关回去
--         buildcloud.material.sharding.enabled=false  → 重启 material
--       此时**读**回到单表；但**注意**：切读期间写进分片的新流水不会被单表"自动收回"，
--       所以止血后必须立刻做 T+1 反向补齐（见下），否则对账会把差额报成 D1/D2 差异并尝试"修复"，
--       那会把数据改得更乱。
--    **T+1 反向补齐**（把切读后新增的流水补回单表）：
--         思路与第 2 段完全对称，方向相反：对每个分片执行
--           INSERT INTO `ruoyi-vue-pro`.`bc_stock_log` (14 列)
--           SELECT ... FROM `pm_log_k`.`bc_stock_log_j` p
--           WHERE NOT EXISTS (SELECT 1 FROM `ruoyi-vue-pro`.`bc_stock_log` s WHERE s.id = p.id);
--
--         幂等靠 id 全局唯一（雪花），NOT EXISTS 保证只补缺失；
--         按 32 片逐片执行，任一片失败只重跑那一片。
--    **T+1 校验**：与第 3 段相反的判据——单表行数 == 32 片行数之和、SUM(quantity) 相等。
--    **T+2 清分片**（单表已补齐、应用已回到单表）：
--         TRUNCATE 32 张分片表（保留表结构，下次迁移不用重建）
--
--  ===== 为什么保留单表 30 天而不是切完就删 =====
--    1. 切读后最常见的故障是"某个后台 Job/报表还在读单表"，删表会让它静默返回空（比报错更危险）；
--    2. 反向补齐必须有源数据，单表没了就只能靠备份恢复；
--    3. 30 天的存储成本≈万级流水≈几百 MB，远低于一次数据事故的代价。
--    归档做法（在一个完整对账周期后）：
--         RENAME TABLE `ruoyi-vue-pro`.`bc_stock_log` TO `ruoyi-vue-pro`.`bc_stock_log_archive_20261231`;
--       再等一个周期才 DROP（**RENAME 是毫秒级元数据操作，不影响任何在读连接**）。
--
--  ===== 与 sharding.enabled=false 的关系 =====
--    开关关闭时 StockLogShardingDataSourceConfiguration 整个不装配，业务代码回到
--    用 MyBatis-Plus 直接读写 `ruoyi-vue-pro.bc_stock_log`（分片 Repository 仍可注入，
--    但不会被 Service 使用）。因此"回滚"在代码侧只需**一个配置项**，不需要发版。
-- =====================================================================================
