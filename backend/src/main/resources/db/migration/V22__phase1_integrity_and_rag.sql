-- 乐观锁版本列：boards 与 ai_tasks 状态迁移防覆盖
ALTER TABLE boards ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE ai_tasks ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- 同一用户同一幂等键只允许一个任务
CREATE UNIQUE INDEX uq_ai_tasks_owner_idempotency
    ON ai_tasks (owner_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- 令牌版本：登出/改密/改邮箱后旧令牌失效
ALTER TABLE users ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0;

-- 自由元素引用的资产增加外键：资产删除时置空，避免悬挂引用
UPDATE board_canvas_elements e
   SET asset_id = NULL
 WHERE e.asset_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM assets a WHERE a.id = e.asset_id);

ALTER TABLE board_canvas_elements
    ADD CONSTRAINT fk_canvas_elements_asset
    FOREIGN KEY (asset_id) REFERENCES assets (id) ON DELETE SET NULL;

CREATE INDEX idx_canvas_elements_asset ON board_canvas_elements (asset_id) WHERE asset_id IS NOT NULL;

-- 资料向量化状态：PENDING / VECTORIZING / READY / FAILED
ALTER TABLE source_files ADD COLUMN vector_status VARCHAR(32) NOT NULL DEFAULT 'PENDING';
ALTER TABLE source_files ADD COLUMN vector_error VARCHAR(1000);

UPDATE source_files f
   SET vector_status = 'READY'
 WHERE EXISTS (SELECT 1 FROM document_chunks c WHERE c.source_file_id = f.id);

-- RAG 检索索引：同文件块序号唯一 + 向量 HNSW 索引
CREATE UNIQUE INDEX uq_document_chunks_file_chunk ON document_chunks (source_file_id, chunk_index);
CREATE INDEX idx_document_chunks_embedding_hnsw ON document_chunks USING hnsw (embedding vector_cosine_ops);
