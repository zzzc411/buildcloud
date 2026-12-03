-- =====================================================================================
-- 字典数据表补索引（2026-12-04）
--
-- 问题：system_dict_data 只有主键索引，而字典查询固定按 (dict_type, deleted) 过滤
--       并按 sort 排序。EXPLAIN 实测：
--         type=ALL, rows=2062, Extra: Using where; Using filesort
--       即每次下拉框取值都全表扫描 + 临时表排序。
--
-- 影响：当前 2062 行、453 种字典类型，耗时 44ms 尚可接受；
--       但字典项会随业务持续增长，且该表被前端每个页面高频读取，
--       不补索引属可预见的技术债。
--
-- 索引设计：(dict_type, deleted, sort)
--   - dict_type 为等值条件，放最左
--   - deleted 为等值条件（bit(1)），跟随其后可进一步收窄
--   - sort 为排序列，放最后让 MySQL 直接走索引顺序，消除 filesort
--   与基座 ruoyi-vue-pro 上游的 idx_dict_type 保持兼容（前缀一致）。
--
-- 可重复执行：建索引前判断是否已存在。
-- 执行：mysql -u<user> -p"<PWD>" ruoyi-vue-pro < 20-dict-data-index.sql
-- =====================================================================================

SET @exist := (SELECT COUNT(*) FROM information_schema.statistics
               WHERE table_schema = DATABASE()
                 AND table_name = 'system_dict_data'
                 AND index_name = 'idx_dict_type_deleted_sort');

SET @sql := IF(@exist = 0,
  'ALTER TABLE `system_dict_data` ADD INDEX `idx_dict_type_deleted_sort` (`dict_type`, `deleted`, `sort`)',
  'SELECT ''索引已存在，跳过'' AS msg');

PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 复核：应命中 idx_dict_type_deleted_sort，且不再出现 Using filesort
EXPLAIN SELECT * FROM `system_dict_data`
WHERE deleted = 0 AND dict_type = 'ai1_knowledge_document_status' ORDER BY sort ASC;
