-- =====================================================================================
-- 演示 Mock 数据（2026-12-04）
--
-- 目的：自研四域 9 个页面中 7 个无数据，演示时无法展示链路。
--       本脚本让每个页面至少 5 条数据，且记录之间形成完整关联链：
--
--   项目 → 里程碑 / 成员 → 成本
--   合同 → 付款计划 → 付款记录
--   物料分类 → 物料 → 库存
--   供应商
--   报表任务
--
-- 前置：bc_requisition(2996) 与 bc_stock_log(1644) 已有数据，本脚本只补空表。
-- 幂等：先按业务单号前缀 DEMO- 清理，再插入，可重复执行。
-- 租户：tenant_id = 1（与当前登录账号一致）
-- 执行：mysql -u<user> -p"<PWD>" ruoyi-vue-pro < 21-demo-mock-data.sql
-- =====================================================================================

SET @TENANT = 1;
SET @NOW = NOW();

-- ------------------------------------------------------------------ 清理旧演示数据
DELETE FROM `bc_project_member`           WHERE `project_id` IN (SELECT id FROM `bc_project` WHERE `project_no` LIKE 'DEMO-%');
DELETE FROM `bc_project_milestone`        WHERE `project_id` IN (SELECT id FROM `bc_project` WHERE `project_no` LIKE 'DEMO-%');
DELETE FROM `bc_project_cost`             WHERE `project_id` IN (SELECT id FROM `bc_project` WHERE `project_no` LIKE 'DEMO-%');
DELETE FROM `bc_contract_payment_record`  WHERE `contract_id` IN (SELECT id FROM `bc_contract` WHERE `contract_no` LIKE 'DEMO-%');
DELETE FROM `bc_contract_payment_plan`    WHERE `contract_id` IN (SELECT id FROM `bc_contract` WHERE `contract_no` LIKE 'DEMO-%');
DELETE FROM `bc_contract`                 WHERE `contract_no` LIKE 'DEMO-%';
DELETE FROM `bc_material_stock`           WHERE `material_id` IN (SELECT id FROM `bc_material` WHERE `material_no` LIKE 'DEMO-%');
DELETE FROM `bc_material`                 WHERE `material_no` LIKE 'DEMO-%';
DELETE FROM `bc_material_category`        WHERE `code` LIKE 'DEMO-%';
DELETE FROM `bc_supplier`                 WHERE `supplier_no` LIKE 'DEMO-%';
DELETE FROM `bc_report_job`               WHERE `job_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 1. 项目（6 条）
-- ⚠️ 关键：bc_requisition 已有 2996 条数据，全部指向 project_id=8001，
--    但 bc_project 中原本没有 id=8001 的记录（孤儿数据，页面上项目名为空）。
--    因此这里第一个项目显式使用 id=8001，让申领 ↔ 项目对得上，
--    演示「申领管理 → 关联项目」时能显示真实项目名。
INSERT INTO `bc_project`
(`id`, `project_no`, `project_name`, `project_type`, `status`, `province_name`, `city_name`, `address`,
 `build_unit`, `contract_amount`, `plan_start_date`, `plan_end_date`, `manager_user_id`, `dept_id`,
 `remark`, `approval_status`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
VALUES
(8001, 'DEMO-P001', '滨江国际商务中心一期', 1, 1, '广东省', '深圳市', '南山区科技园南区 A 栋',
 '深圳滨江置业有限公司', 128000000.00, '2026-01-15', '2027-12-30', 1, 103,
 '超高层办公楼，地上 38 层地下 3 层（关联 2996 条申领数据）', 2, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(NULL, 'DEMO-P002', '新城花园住宅小区二期', 2, 1, '广东省', '深圳市', '龙岗区中心城西路',
 '新城房地产开发有限公司', 86000000.00, '2026-02-01', '2027-08-31', 1, 103,
 '12 栋小高层住宅，含地下车库', 2, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(NULL, 'DEMO-P003', '市政道路改造工程（滨河路）', 3, 1, '广东省', '深圳市', '福田区滨河大道沿线',
 '深圳市交通运输局', 42000000.00, '2026-03-10', '2026-11-30', 1, 103,
 '全长 4.2 公里，含排水管网改造', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(NULL, 'DEMO-P004', '工业园区标准厂房三期', 1, 2, '广东省', '东莞市', '松山湖高新区北区',
 '东莞松山湖控股集团', 67500000.00, '2025-09-01', '2026-12-31', 1, 103,
 '钢结构厂房 4 栋，总建筑面积 5.2 万平米', 2, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(NULL, 'DEMO-P005', '实验中学新校区建设项目', 4, 1, '广东省', '广州市', '番禺区大学城东侧',
 '广州市教育局', 156000000.00, '2026-04-01', '2028-06-30', 1, 103,
 '含教学楼、体育馆、宿舍楼及运动场', -1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(NULL, 'DEMO-P006', '滨江景观带及配套公园', 3, 0, '广东省', '深圳市', '南山区前海滨海长廊',
 '前海深港现代服务业合作区管理局', 33000000.00, '2026-06-01', '2027-03-31', 1, 103,
 '滨水景观改造，含亲水平台与绿道', -1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0');

-- ------------------------------------------------------------------ 2. 项目里程碑（每项目 3-4 条）
INSERT INTO `bc_project_milestone`
(`project_id`, `milestone_name`, `plan_date`, `actual_date`, `weight`, `status`, `sort`, `remark`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, m.name, m.pdate, m.adate, m.w, m.st, m.so, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT '基础开工' AS name, '2026-01-15' AS pdate, '2026-01-18' AS adate, 15.00 AS w, 2 AS st, 1 AS so
  UNION ALL SELECT '主体结构封顶', '2026-08-30', NULL, 35.00, 1, 2
  UNION ALL SELECT '竣工验收', '2027-12-30', NULL, 30.00, 0, 3
  UNION ALL SELECT '交付使用', '2027-12-30', NULL, 20.00, 0, 4
) m
WHERE p.`project_no` = 'DEMO-P001';

INSERT INTO `bc_project_milestone`
(`project_id`, `milestone_name`, `plan_date`, `actual_date`, `weight`, `status`, `sort`, `remark`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, m.name, m.pdate, m.adate, m.w, m.st, m.so, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT '土方开挖' AS name, '2026-02-01' AS pdate, '2026-02-05' AS adate, 10.00 AS w, 2 AS st, 1 AS so
  UNION ALL SELECT '主体施工', '2026-09-15', NULL, 45.00, 1, 2
  UNION ALL SELECT '装饰装修', '2027-05-31', NULL, 30.00, 0, 3
  UNION ALL SELECT '竣工验收', '2027-08-31', NULL, 15.00, 0, 4
) m
WHERE p.`project_no` = 'DEMO-P002';

INSERT INTO `bc_project_milestone`
(`project_id`, `milestone_name`, `plan_date`, `actual_date`, `weight`, `status`, `sort`, `remark`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, m.name, m.pdate, m.adate, m.w, m.st, m.so, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT '道路破除' AS name, '2026-03-10' AS pdate, '2026-03-12' AS adate, 20.00 AS w, 2 AS st, 1 AS so
  UNION ALL SELECT '管网施工', '2026-06-30', NULL, 40.00, 1, 2
  UNION ALL SELECT '路面摊铺', '2026-10-31', NULL, 40.00, 0, 3
) m
WHERE p.`project_no` = 'DEMO-P003';

-- 其余项目各 2 条，保证里程碑总数充足
INSERT INTO `bc_project_milestone`
(`project_id`, `milestone_name`, `plan_date`, `actual_date`, `weight`, `status`, `sort`, `remark`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, m.name, m.pdate, m.adate, m.w, m.st, m.so, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT '主体完工' AS name, '2026-10-31' AS pdate, '2026-11-05' AS adate, 60.00 AS w, 2 AS st, 1 AS so
  UNION ALL SELECT '竣工验收', '2026-12-31', NULL, 40.00, 1, 2
) m
WHERE p.`project_no` IN ('DEMO-P004', 'DEMO-P005', 'DEMO-P006');

-- ------------------------------------------------------------------ 3. 项目成员（每项目 3 条）
-- ⚠️ 唯一键是 uk_project_user(tenant_id, project_id, user_id)，不含 project_role，
--    因此同一项目下的 3 条成员必须用不同 user_id（这里用系统里真实的 3 个用户）。
INSERT INTO `bc_project_member`
(`project_id`, `user_id`, `project_role`, `remark`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, u.uid, u.role, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT 1 AS uid, 1 AS role
  UNION ALL SELECT 100, 2
  UNION ALL SELECT 113, 3
) u
WHERE p.`project_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 4. 项目成本（每项目 2 条）
-- 注意：bc_project_cost 实际只有 cost_type / amount，没有 occur_date / remark 列
INSERT INTO `bc_project_cost`
(`project_id`, `cost_type`, `amount`, `tenant_id`, `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, c.ct, c.amt, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT 1 AS ct, 5800000.00 AS amt
  UNION ALL SELECT 2, 12400000.00
) c
WHERE p.`project_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 5. 合同（6 条）
INSERT INTO `bc_contract`
(`contract_no`, `contract_name`, `project_id`, `direction`, `amount`, `sign_date`, `status`,
 `party_a`, `party_b`, `paid_amount`, `remark`, `approval_status`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT x.cno, x.cname, p.id, x.dir, x.amt, x.sd, x.st, x.pa, x.pb, x.paid, NULL, x.ap, @TENANT,
       'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN (
  SELECT 'DEMO-C001' AS cno, '主体结构施工总承包合同' AS cname, 'DEMO-P001' AS pno,
         1 AS dir, 76000000.00 AS amt, '2026-01-20' AS sd, 2 AS st,
         '深圳滨江置业有限公司' AS pa, '中建八局第一建设有限公司' AS pb,
         22800000.00 AS paid, 2 AS ap
  UNION ALL SELECT 'DEMO-C002', '机电安装分包合同', 'DEMO-P001',
         1, 18500000.00, '2026-03-05', 1,
         '深圳滨江置业有限公司', '深圳华力机电工程有限公司', 3700000.00, 2
  UNION ALL SELECT 'DEMO-C003', '住宅楼主体工程合同', 'DEMO-P002',
         1, 52000000.00, '2026-02-10', 2,
         '新城房地产开发有限公司', '广东建工集团', 15600000.00, 2
  UNION ALL SELECT 'DEMO-C004', '景观绿化工程合同', 'DEMO-P002',
         1, 9800000.00, '2026-04-01', 1,
         '新城房地产开发有限公司', '深圳绿源园林工程有限公司', 1960000.00, 1
  UNION ALL SELECT 'DEMO-C005', '道路沥青供应合同', 'DEMO-P003',
         2, 6300000.00, '2026-03-15', 2,
         '深圳市交通运输局', '深圳路桥材料有限公司', 6300000.00, 2
  UNION ALL SELECT 'DEMO-C006', '钢结构加工制作合同', 'DEMO-P004',
         1, 24000000.00, '2025-09-10', 2,
         '东莞松山湖控股集团', '东莞精工钢结构有限公司', 24000000.00, 2
) x ON p.`project_no` = x.pno;

-- ------------------------------------------------------------------ 6. 付款计划（每合同 3 条）
INSERT INTO `bc_contract_payment_plan`
(`contract_id`, `period`, `plan_amount`, `plan_date`, `status`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT c.id, pl.period, ROUND(c.`amount` * pl.ratio, 2), pl.pdate, pl.st, NULL, @TENANT,
       'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_contract` c
JOIN (
  SELECT 1 AS period, 0.30 AS ratio, '2026-06-30' AS pdate, 2 AS st
  UNION ALL SELECT 2, 0.40, '2026-12-31', 1
  UNION ALL SELECT 3, 0.30, '2027-06-30', 0
) pl
WHERE c.`contract_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 7. 付款记录（每合同 2 条）
INSERT INTO `bc_contract_payment_record`
(`contract_id`, `approval_no`, `amount`, `pay_date`, `type`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT c.id, CONCAT('DEMO-PAY-', c.id, '-', r.seq),
       ROUND(c.`amount` * r.ratio, 2), r.pdate, 1, NULL, @TENANT,
       'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_contract` c
JOIN (
  SELECT 1 AS seq, 0.15 AS ratio, '2026-06-30' AS pdate
  UNION ALL SELECT 2, 0.15, '2026-12-31'
) r
WHERE c.`contract_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 8. 物料分类（5 条）
INSERT INTO `bc_material_category`
(`parent_id`, `name`, `code`, `sort`, `status`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
VALUES
(0, '钢材',   'DEMO-CAT-01', 1, 0, '螺纹钢、圆钢、型钢', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(0, '混凝土', 'DEMO-CAT-02', 2, 0, '商品混凝土、预制构件', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(0, '水泥',   'DEMO-CAT-03', 3, 0, '散装水泥、袋装水泥', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(0, '砂石料', 'DEMO-CAT-04', 4, 0, '中砂、碎石、级配砂石', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
(0, '管材',   'DEMO-CAT-05', 5, 0, 'PVC 管、PE 管、镀锌钢管', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0');

-- ------------------------------------------------------------------ 9. 物料（10 条）
INSERT INTO `bc_material`
(`material_no`, `name`, `spec`, `unit`, `category_id`, `status`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT m.mno, m.name, m.spec, m.unit, cat.id, 0, NULL, @TENANT,
       'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_material_category` cat
JOIN (
  SELECT 'DEMO-M001' AS mno, 'HRB400 螺纹钢' AS name, 'Φ20mm' AS spec, '吨' AS unit, 'DEMO-CAT-01' AS cat
  UNION ALL SELECT 'DEMO-M002', 'HRB400 螺纹钢', 'Φ25mm', '吨', 'DEMO-CAT-01'
  UNION ALL SELECT 'DEMO-M003', 'C30 商品混凝土', '坍落度 180±20mm', '立方米', 'DEMO-CAT-02'
  UNION ALL SELECT 'DEMO-M004', 'C35 商品混凝土', '坍落度 180±20mm', '立方米', 'DEMO-CAT-02'
  UNION ALL SELECT 'DEMO-M005', 'P.O 42.5 水泥', '散装', '吨', 'DEMO-CAT-03'
  UNION ALL SELECT 'DEMO-M006', '中砂', '细度模数 2.3-3.0', '立方米', 'DEMO-CAT-04'
  UNION ALL SELECT 'DEMO-M007', '碎石', '5-25mm 连续级配', '立方米', 'DEMO-CAT-04'
  UNION ALL SELECT 'DEMO-M008', 'PVC-U 排水管', 'De110', '米', 'DEMO-CAT-05'
  UNION ALL SELECT 'DEMO-M009', '镀锌钢管', 'DN100', '米', 'DEMO-CAT-05'
  UNION ALL SELECT 'DEMO-M010', 'PE 给水管', 'De200 PN1.0', '米', 'DEMO-CAT-05'
) m ON cat.`code` = m.cat;

-- ------------------------------------------------------------------ 10. 库存（每项目 × 前 3 种物料）
INSERT INTO `bc_material_stock`
(`project_id`, `material_id`, `available_qty`, `locked_qty`, `version`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
SELECT p.id, m.id,
       CAST(100 + (p.id % 7) * 25.5 AS DECIMAL(18,3)),
       CAST((p.id % 3) * 5 AS DECIMAL(18,3)),
       0, NULL, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'
FROM `bc_project` p
JOIN `bc_material` m ON m.`material_no` IN ('DEMO-M001', 'DEMO-M003', 'DEMO-M005')
WHERE p.`project_no` LIKE 'DEMO-%';

-- ------------------------------------------------------------------ 11. 供应商（6 条）
INSERT INTO `bc_supplier`
(`supplier_no`, `name`, `contact_person`, `contact_phone`, `address`, `status`, `remark`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
VALUES
('DEMO-S001', '宝钢湛江钢铁有限公司', '陈建国', '13800138001', '广东省湛江市东海岛经济开发试验区', 0, '钢材主供应商', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-S002', '华润水泥（惠州）有限公司', '李秀兰', '13800138002', '广东省惠州市博罗县罗阳镇', 0, '水泥主供应商', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-S003', '深圳市海丰混凝土有限公司', '王海峰', '13800138003', '广东省深圳市宝安区沙井街道', 0, '商品混凝土', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-S004', '东莞长安砂石料场', '张明远', '13800138004', '广东省东莞市长安镇', 0, '砂石骨料', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-S005', '联塑管材深圳经销处', '刘志强', '13800138005', '广东省深圳市龙华区民治街道', 0, '管材管件', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-S006', '广州建材贸易有限公司', '赵敏华', '13800138006', '广东省广州市黄埔区科学城', 1, '综合建材（已停用）', @TENANT, 'admin', @NOW, 'admin', @NOW, b'0');

-- ------------------------------------------------------------------ 12. 报表任务（6 条）
INSERT INTO `bc_report_job`
(`job_no`, `report_type`, `query_params`, `status`, `file_url`, `fail_reason`, `total_rows`,
 `retry_count`, `shard_index`, `shard_total`, `progress`, `request_user_id`, `tenant_id`,
 `creator`, `create_time`, `updater`, `update_time`, `deleted`)
VALUES
('DEMO-JOB-001', 1, '{"projectId":1,"startDate":"2026-01-01","endDate":"2026-12-31"}', 2, '/demo/report/project-cost.xlsx', NULL, 1280, 0, 0, 1, '100%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-JOB-002', 2, '{"projectId":1,"materialId":null}', 2, '/demo/report/material-consume.xlsx', NULL, 3420, 0, 0, 1, '100%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-JOB-003', 3, '{"contractId":1}', 2, '/demo/report/payment.xlsx', NULL, 156, 0, 0, 1, '100%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-JOB-004', 1, '{"projectId":2,"startDate":"2026-01-01","endDate":"2026-12-31"}', 1, NULL, NULL, 0, 0, 0, 1, '45%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-JOB-005', 2, '{"projectId":3}', 3, NULL, '查询超时：数据量超过单批上限', 0, 2, 0, 1, '0%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0'),
('DEMO-JOB-006', 3, '{"contractId":2}', 0, NULL, NULL, 0, 0, 0, 1, '0%', 1, @TENANT, 'admin', @NOW, 'admin', @NOW, b'0');

-- ------------------------------------------------------------------ 复核
SELECT 'bc_project' AS t, COUNT(*) AS cnt FROM `bc_project` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_project_milestone', COUNT(*) FROM `bc_project_milestone` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_project_member', COUNT(*) FROM `bc_project_member` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_project_cost', COUNT(*) FROM `bc_project_cost` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_contract', COUNT(*) FROM `bc_contract` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_contract_payment_plan', COUNT(*) FROM `bc_contract_payment_plan` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_contract_payment_record', COUNT(*) FROM `bc_contract_payment_record` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_material_category', COUNT(*) FROM `bc_material_category` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_material', COUNT(*) FROM `bc_material` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_material_stock', COUNT(*) FROM `bc_material_stock` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_supplier', COUNT(*) FROM `bc_supplier` WHERE `deleted` = b'0'
UNION ALL SELECT 'bc_report_job', COUNT(*) FROM `bc_report_job` WHERE `deleted` = b'0';
