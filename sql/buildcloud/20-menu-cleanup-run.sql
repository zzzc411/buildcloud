-- 菜单精准清理：只保留后端已实现的功能
SET NAMES utf8mb4;

DROP TABLE IF EXISTS tmp_del_l1, tmp_del_l2, tmp_del_l3, tmp_del_l4;

-- 第 1 层：要删的顶级菜单（基座的其它业务域与演示菜单）
CREATE TABLE tmp_del_l1 (id BIGINT PRIMARY KEY);
INSERT INTO tmp_del_l1 (id) VALUES
  (22429),   -- 工作台
  (194),     -- 芋道官网
  (347), (348),  -- Boot/Cloud 开发文档
  (114),     -- 支付管理
  (207),     -- 报表管理（基座 AjReport，不是自研 report）
  (373),     -- 会员中心
  (449),     -- MALL 商城
  (12940),   -- EAM
  (22430),   -- 图表中心
  (20738),   -- AI2
  (480),     -- CRM
  (597),     -- ERP
  (1348),    -- WMS
  (959),     -- MES
  (8200),    -- OA
  (1476),    -- HRM
  (1894),    -- FMS
  (8000),    -- PMS
  (791),     -- AI（基座）
  (20410),   -- AI Agent
  (860),     -- IoT
  (1418),    -- IM
  (272),     -- MP
  (1637);    -- CMS

-- 第 2/3/4 层：递归收集后代
CREATE TABLE tmp_del_l2 (id BIGINT PRIMARY KEY);
INSERT INTO tmp_del_l2 SELECT id FROM system_menu WHERE parent_id IN (SELECT id FROM tmp_del_l1);

CREATE TABLE tmp_del_l3 (id BIGINT PRIMARY KEY);
INSERT INTO tmp_del_l3 SELECT id FROM system_menu WHERE parent_id IN (SELECT id FROM tmp_del_l2);

CREATE TABLE tmp_del_l4 (id BIGINT PRIMARY KEY);
INSERT INTO tmp_del_l4 SELECT id FROM system_menu WHERE parent_id IN (SELECT id FROM tmp_del_l3);

-- 统计将删除的数量
SELECT CONCAT('将删除菜单数: ',
  (SELECT COUNT(*) FROM tmp_del_l1) + (SELECT COUNT(*) FROM tmp_del_l2)
  + (SELECT COUNT(*) FROM tmp_del_l3) + (SELECT COUNT(*) FROM tmp_del_l4)) AS info;

-- 执行删除（先清角色关联，再删菜单）
DELETE FROM system_role_menu WHERE menu_id IN (
  SELECT id FROM tmp_del_l1 UNION SELECT id FROM tmp_del_l2
  UNION SELECT id FROM tmp_del_l3 UNION SELECT id FROM tmp_del_l4
);

DELETE FROM system_menu WHERE id IN (
  SELECT id FROM tmp_del_l4 UNION SELECT id FROM tmp_del_l3
  UNION SELECT id FROM tmp_del_l2 UNION SELECT id FROM tmp_del_l1
);

-- 顺带删掉基础设施下用不到的开发工具项
DELETE FROM system_role_menu WHERE menu_id IN (19, 83, 18, 25379, 565);
DELETE FROM system_menu WHERE id IN (19, 83, 18, 25379, 565);

DROP TABLE tmp_del_l1, tmp_del_l2, tmp_del_l3, tmp_del_l4;

-- 结果
SELECT CONCAT('剩余顶级菜单:') AS info;
SELECT id, name, path FROM system_menu WHERE parent_id = 0 AND deleted = 0 ORDER BY sort;
