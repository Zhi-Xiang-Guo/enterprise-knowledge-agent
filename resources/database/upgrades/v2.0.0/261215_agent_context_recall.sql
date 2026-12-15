-- 回查会话原话时排除该用户已失效的长期记忆来源。依赖 261019_agent_memory_cursor.sql。
CREATE INDEX IF NOT EXISTS idx_agent_memory_inactive_source
    ON t_agent_memory (user_id, source_message_id) WHERE invalid_at IS NOT NULL;
