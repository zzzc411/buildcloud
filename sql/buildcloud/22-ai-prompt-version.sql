-- =============================================================================
-- 筑云 BuildCloud — AI 消息表加提示词版本列（W8-P12，P5）
--
-- 背景：
--   提示词版本化后，必须知道「每条回答是在哪版提示词下产生的」，
--   否则事后做 A/B 对比时无法归因（改过提示词、也改过记忆策略，分不清是谁的功劳）。
--
-- 可重复执行：MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，
-- 用 information_schema 判断后再执行（见下方 PREPARE 语句）。
-- =============================================================================

SET @col_exists = (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'bc_ai_chat_message'
      AND COLUMN_NAME = 'prompt_version'
);

SET @sql = IF(@col_exists = 0,
    'ALTER TABLE bc_ai_chat_message ADD COLUMN prompt_version VARCHAR(16) NOT NULL DEFAULT '''' COMMENT ''产生该回答时的系统提示词版本'' AFTER llm_model',
    'SELECT ''prompt_version 列已存在，跳过'' AS msg');

PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
