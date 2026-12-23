-- 画布内容 revision 与自由元素规范化表
ALTER TABLE boards ADD COLUMN revision BIGINT NOT NULL DEFAULT 0;

CREATE TABLE board_canvas_elements (
    id UUID PRIMARY KEY,
    board_id UUID NOT NULL REFERENCES boards(id) ON DELETE CASCADE,
    element_id VARCHAR(255) NOT NULL,
    element_type VARCHAR(64) NOT NULL,
    record_json TEXT NOT NULL,
    x DOUBLE PRECISION,
    y DOUBLE PRECISION,
    width DOUBLE PRECISION,
    height DOUBLE PRECISION,
    asset_id UUID,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_canvas_elements_board_element UNIQUE (board_id, element_id)
);

CREATE INDEX idx_canvas_elements_board ON board_canvas_elements (board_id, x, y);

CREATE TABLE board_canvas_bindings (
    id UUID PRIMARY KEY,
    board_id UUID NOT NULL REFERENCES boards(id) ON DELETE CASCADE,
    binding_id VARCHAR(255) NOT NULL,
    binding_type VARCHAR(64) NOT NULL,
    record_json TEXT NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_canvas_bindings_board_binding UNIQUE (board_id, binding_id)
);

CREATE INDEX idx_canvas_bindings_board ON board_canvas_bindings (board_id);
