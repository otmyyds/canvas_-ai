-- 结构补丁按端点查找关联连线时走索引，避免扫描整张画布的连线
create index if not exists idx_board_edges_board_from on board_edges (board_id, from_shape_id);
create index if not exists idx_board_edges_board_to on board_edges (board_id, to_shape_id);
