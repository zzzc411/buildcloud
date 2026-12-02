-- =====================================================================================
-- 筑云 BuildCloud · 菜单最终态（W8-P10）
--
-- 执行顺序：先跑 20-menu-cleanup-run.sql（清掉无关业务域），再跑本脚本（建自研菜单）。
--
-- 最终侧边栏结构：
--   系统管理（基座，保留核心）
--   基础设施（基座，保留文件/定时任务/配置/日志）
--   工作流程（基座，审批流依赖）
--   项目管理   ← 自研
--   合同资金   ← 自研
--   材料管理   ← 自研（性能主战场）
--   报表中心   ← 自研
--   AI 助手    ← 自研
-- =====================================================================================

SET NAMES utf8mb4;

-- ------------------------------------------------------------------ 清理自研号段（幂等）
DELETE FROM system_role_menu WHERE menu_id BETWEEN 9000 AND 9049;
DELETE FROM system_menu WHERE id BETWEEN 9000 AND 9049;

-- ------------------------------------------------------------------ 五个自研目录（type=1）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9000, '项目管理', '', 1, 10, 0, '/buildcloud-project', 'ep:office-building', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9010, '合同资金', '', 1, 20, 0, '/buildcloud-contract', 'ep:money', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9020, '材料管理', '', 1, 30, 0, '/buildcloud-material', 'ep:box', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9030, '报表中心', '', 1, 40, 0, '/buildcloud-report', 'ep:pie-chart', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9040, 'AI 助手', '', 1, 50, 0, '/buildcloud-ai', 'ep:magic-stick', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ 项目管理（9000）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9001, '项目台账', 'project:project:query', 2, 1, 9000, 'project', 'ep:list',
 'project/project/index', 'ProjectList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9002, '查询', 'project:project:query', 3, 1, 9001, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9003, '新增', 'project:project:create', 3, 2, 9001, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9004, '修改', 'project:project:update', 3, 3, 9001, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9005, '删除', 'project:project:delete', 3, 4, 9001, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ 合同资金（9010）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9011, '合同管理', 'project:contract:query', 2, 1, 9010, 'contract', 'ep:document',
 'project/contract/index', 'ContractList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9012, '收付款计划', 'project:contract-payment-plan:query', 2, 2, 9010, 'payment-plan', 'ep:wallet',
 'project/contract/PaymentPlanList', 'PaymentPlanList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ 材料管理（9020）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9021, '申领管理', 'material:requisition:query', 2, 1, 9020, 'requisition', 'ep:document-add',
 'material/requisition/index', 'RequisitionList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9022, '提交', 'material:requisition:submit', 3, 1, 9021, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9023, '删除', 'material:requisition:delete', 3, 2, 9021, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9024, '库存查询', 'material:stock:query', 2, 2, 9020, 'stock', 'ep:box',
 'material/stock/index', 'MaterialStock', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9025, '库存对账', 'material:stock-reconcile:trigger', 3, 1, 9024, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9026, '物料管理', 'material:material:query', 2, 3, 9020, 'material', 'ep:goods',
 'material/material/index', 'MaterialList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9027, '供应商管理', 'material:supplier:query', 2, 4, 9020, 'supplier', 'ep:shop',
 'material/supplier/index', 'SupplierList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9028, '物料分类', 'material:material-category:query', 2, 5, 9020, 'category', 'ep:menu',
 'material/category/index', 'MaterialCategoryList', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ 报表中心（9030）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9031, '报表看板', 'report:summary:query', 2, 1, 9030, 'dashboard', 'ep:data-analysis',
 'report/dashboard/index', 'ReportDashboard', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0'),
(9032, '创建导出任务', 'report:job:create', 3, 1, 9031, '', '', NULL, NULL, 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ AI 助手（9040）
-- 前端页面未开发，先保留目录占位（避免上线后再改 SQL 结构）
INSERT INTO system_menu (id, name, permission, type, sort, parent_id, path, icon,
                         component, component_name, status, visible, keep_alive, always_show,
                         creator, create_time, updater, update_time, deleted)
VALUES
(9041, '知识库问答', 'ai:qa:query', 2, 1, 9040, 'qa', 'ep:chat-dot-round',
 'ai/qa/index', 'AiQa', 0, b'1', b'1', b'1', '1', NOW(), '1', NOW(), b'0');

-- ------------------------------------------------------------------ 删除用不到的基座菜单项
-- OA 示例（自研审批流不用基座 OA 示例）
DELETE FROM system_role_menu WHERE menu_id IN (SELECT id FROM system_menu WHERE parent_id = 3);
DELETE FROM system_menu WHERE parent_id = 3 OR id = 3;

-- ------------------------------------------------------------------ 授权给超管角色（role_id=1）
-- 为什么不靠手工勾选：菜单新增后需要 role_menu 关联才会显示，
-- 直接给超管角色全量授权，避免每次改 SQL 都要去界面点一遍。
INSERT IGNORE INTO system_role_menu (role_id, menu_id, creator, create_time, updater, update_time, deleted, tenant_id)
SELECT 1, id, '1', NOW(), '1', NOW(), b'0', 1
FROM system_menu WHERE deleted = 0;

-- ------------------------------------------------------------------ 验证
SELECT '=== 最终顶级菜单 ===' AS info;
SELECT id, name, path, sort FROM system_menu WHERE parent_id = 0 AND deleted = 0 ORDER BY sort;
SELECT CONCAT('菜单总数: ', COUNT(*)) AS info FROM system_menu WHERE deleted = 0;
