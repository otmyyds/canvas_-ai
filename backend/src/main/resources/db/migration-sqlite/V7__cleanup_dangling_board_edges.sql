-- 清理历史遗留的悬空连线：端点节点已不存在时，前端创建画布元素绑定会崩溃
DELETE FROM board_edges
WHERE NOT EXISTS (SELECT 1 FROM shapes s WHERE s.id = board_edges.from_shape_id)
   OR NOT EXISTS (SELECT 1 FROM shapes s WHERE s.id = board_edges.to_shape_id);
