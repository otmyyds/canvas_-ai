-- 画布连线按父节点排序读取的覆盖索引
CREATE INDEX idx_board_edges_board_sort ON board_edges (board_id, sort_order, created_at);
