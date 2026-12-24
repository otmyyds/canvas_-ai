-- 步骤执行过程中的工作日志（JSON 字符串数组，存于本表列内，不额外建关联表）
ALTER TABLE ai_task_steps ADD COLUMN work_logs TEXT;
