-- =====================================================================================
-- 筑云 BuildCloud · 菜单清理与重建（W8-P10）
--
-- 目标：侧边栏只保留**后端真正实现**的功能，去掉基座自带的演示/其它业务域菜单。
--
-- 【保留的三类菜单】
--   1. 系统管理（/system）   —— 基座，后端完整
--   2. 基础设施（/infra）    —— 基座，保留文件/日志/定时任务/配置等实用项
--   3. 工作流程（/bpm）      —— 基座，审批流是自研模块的依赖
--   4. 自研四域（9000~9040） —— project / contract / material / report / ai
--
-- 【删除的菜单】（后端未实现或与本项目无关）
--   工作台、Boot/Cloud 开发文档、支付管理、报表管理(基座)、会员中心、
--   MALL 商城、EAM、图表中心、AI2、CRM、ERP、WMS、MES、OA、HRM、
--   FMS、PMS、AI(基座)、AI Agent、IoT、IM、MP、CMS
--
-- 【安全说明】本脚本**只删除明确列出的 id**，不做「不在白名单就删」这种写法——
--   上一版用 `NOT IN` 把顶级菜单自己删掉了（W8 实测事故），
--   教训：白名单式删除必须显式列出黑名单，宁可多写几行。
--
-- 【可重复执行】先删子菜单再删父菜单，重复执行结果一致。
-- =====================================================================================

SET NAMES utf8mb4;

-- ------------------------------------------------------------------ 明确列出要删的顶级菜单 id
-- 这些是基座 sql/mysql/ruoyi-vue-pro.sql 里定义的其它业务域与演示菜单
DROP TABLE IF EXISTS tmp_del_menu;
CREATE TABLE tmp_del_menu (id BIGINT PRIMARY KEY);
DELETE FROM tmp_del_menu;

INSERT INTO tmp_del_menu (id) VALUES
  (22429),   -- 工作台
  (194),     -- 芋道官网
  (347), (348),  -- Boot / Cloud 开发文档
  (114),     -- 支付管理
  (207),     -- 报表管理（基座 AjReport，非自研 report）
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

-- ------------------------------------------------------------------ 递归收集这些菜单的所有后代
-- MySQL 8 支持递归 CTE，比手写多层 IN 更可靠
INSERT IGNORE INTO tmp_del_menu (id)
WITH RECURSIVE sub AS (
    SELECT id FROM system_menu WHERE parent_id IN (SELECT id FROM tmp_del_menu)
    UNION ALL
    SELECT m.id FROM system_menu m JOIN sub s ON m.parent_id = s.id
)
SELECT id FROM sub;

-- ------------------------------------------------------------------ 执行删除
DELETE FROM system_role_menu WHERE menu_id IN (SELECT id FROM tmp_del_menu);
DELETE FROM system_menu WHERE id IN (SELECT id FROM tmp_del_menu);

DROP TABLE IF EXISTS tmp_del_menu;

-- ------------------------------------------------------------------ 顺带清掉基础设施下用不到的项
-- 保留：文件、API 日志、错误日志、定时任务、配置、数据源、Redis、服务器监控
-- 删除：代码生成、代码生成案例、表单构建、SSE 推送、WebSocket 推送（开发工具，业务不用）
DELETE FROM system_role_menu WHERE menu_id IN (19, 83, 18, 25379, 565);
DELETE FROM system_menu WHERE id IN (19, 83, 18, 25379, 565);

-- ------------------------------------------------------------------ 验证
-- SELECT id, name, type, path FROM system_menu WHERE parent_id = 0 AND deleted = 0 ORDER BY sort;
