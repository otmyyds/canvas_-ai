package com.picturecreate.doccanvas.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;
import com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse;
import com.picturecreate.doccanvas.api.dto.BoardMutationDtos.BoardMutationResponse;
import com.picturecreate.doccanvas.api.dto.StructurePatchDtos.PatchEdge;
import com.picturecreate.doccanvas.api.dto.StructurePatchDtos.PatchShape;
import com.picturecreate.doccanvas.api.dto.StructurePatchDtos.StructurePatchRequest;
import com.picturecreate.doccanvas.domain.Board;

/**
 * 应用手工结构编辑的撤销/重做补丁。
 *
 * 前端持有完整结构数据，撤销/重做只需要把操作前后差异里的节点/连线按原始 UUID 写回或删除。
 * 这里必须走 JDBC：实体主键是 @GeneratedValue，JPA 保存带指定 id 的已删除节点会重新生成 id；
 * 而前端 tldraw 元素 id、自由图形绑定以及后续撤销链都依赖原 id 不变。
 * 同一套 JDBC 参数绑定同时兼容 PostgreSQL 与轻量版 SQLite。
 */
@Service
public class BoardStructurePatchService {

    private static final Logger log = LoggerFactory.getLogger(BoardStructurePatchService.class);

    /** SQLite 单条语句参数数量有限，批量查询按小批次拆分 */
    private static final int QUERY_CHUNK_SIZE = 300;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final BoardService boardService;

    public BoardStructurePatchService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper,
            BoardService boardService) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.boardService = boardService;
    }

    @Transactional
    public BoardMutationResponse apply(UUID boardId, CurrentUser user, StructurePatchRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("缺少结构补丁内容");
        }
        Board board = boardService.lockForEdit(boardId, user, request.expectedRevision());
        Instant now = Instant.now();

        List<UUID> removeShapeIds = uniqueIds(request.removeShapeIds());
        List<UUID> requestedRemoveEdgeIds = uniqueIds(request.removeEdgeIds());
        List<ShapeRow> upsertShapes = normalizeShapes(boardId, request.upsertShapes(), now);
        List<EdgeRow> upsertEdges = normalizeEdges(boardId, request.upsertEdges(), now);

        Set<UUID> upsertShapeIds = new LinkedHashSet<>();
        for (ShapeRow shape : upsertShapes) {
            if (!upsertShapeIds.add(shape.id())) {
                throw new IllegalArgumentException("节点补丁中存在重复 id：" + shape.id());
            }
        }
        Set<UUID> removeShapeSet = new LinkedHashSet<>(removeShapeIds);
        for (UUID id : upsertShapeIds) {
            if (removeShapeSet.contains(id)) {
                throw new IllegalArgumentException("节点不能同时新增/更新与删除：" + id);
            }
        }
        Set<UUID> upsertEdgeIds = new LinkedHashSet<>();
        for (EdgeRow edge : upsertEdges) {
            if (!upsertEdgeIds.add(edge.id())) {
                throw new IllegalArgumentException("连线补丁中存在重复 id：" + edge.id());
            }
        }
        Set<UUID> removeEdgeSet = new LinkedHashSet<>(requestedRemoveEdgeIds);
        for (UUID id : upsertEdgeIds) {
            if (removeEdgeSet.contains(id)) {
                throw new IllegalArgumentException("连线不能同时新增/更新与删除：" + id);
            }
        }

        // 一次取出所有涉及节点（更新/删除 + 新连线的端点）的归属，既校验越权也校验端点是否存在
        Set<UUID> touchedShapeIds = new LinkedHashSet<>(upsertShapeIds);
        touchedShapeIds.addAll(removeShapeSet);
        for (EdgeRow edge : upsertEdges) {
            touchedShapeIds.add(edge.fromShapeId());
            touchedShapeIds.add(edge.toShapeId());
        }
        Map<UUID, UUID> shapeOwners = queryOwners("shapes", new ArrayList<>(touchedShapeIds));
        for (UUID id : touchedShapeIds) {
            UUID owner = shapeOwners.get(id);
            if (owner != null && !owner.equals(boardId)) {
                throw new IllegalArgumentException("节点不属于当前画布：" + id);
            }
        }
        for (EdgeRow edge : upsertEdges) {
            validateEdgeEndpoint(boardId, edge.fromShapeId(), upsertShapeIds, removeShapeSet, shapeOwners);
            validateEdgeEndpoint(boardId, edge.toShapeId(), upsertShapeIds, removeShapeSet, shapeOwners);
        }

        Set<UUID> touchedEdgeIds = new LinkedHashSet<>(upsertEdgeIds);
        touchedEdgeIds.addAll(removeEdgeSet);
        Map<UUID, UUID> edgeOwners = queryOwners("board_edges", new ArrayList<>(touchedEdgeIds));
        for (UUID id : touchedEdgeIds) {
            UUID owner = edgeOwners.get(id);
            if (owner != null && !owner.equals(boardId)) {
                throw new IllegalArgumentException("连线不属于当前画布：" + id);
            }
        }

        // 删除节点时连带清理其所有连线：即使前端补丁漏传了某条关联边，也不能留下悬空连线
        Set<UUID> edgeIdsToDelete = new LinkedHashSet<>();
        for (UUID id : requestedRemoveEdgeIds) {
            if (boardId.equals(edgeOwners.get(id))) {
                edgeIdsToDelete.add(id);
            }
        }
        for (UUID incident : queryIncidentEdgeIds(boardId, removeShapeIds)) {
            edgeIdsToDelete.add(incident);
        }

        deleteEdges(boardId, new ArrayList<>(edgeIdsToDelete));
        deleteShapes(boardId, removeShapeIds);
        upsertShapes(boardId, upsertShapes, shapeOwners, now);
        upsertEdges(boardId, upsertEdges, edgeOwners, now);

        Set<UUID> allRemovedEdgeIds = new LinkedHashSet<>(requestedRemoveEdgeIds);
        allRemovedEdgeIds.addAll(edgeIdsToDelete);
        List<UUID> removedEdgeIds = new ArrayList<>(allRemovedEdgeIds);
        List<ShapeResponse> changedShapes = upsertShapes.stream()
                .map(row -> new ShapeResponse(row.id(), boardId, row.title(), row.shape(), row.level(),
                        row.x(), row.y(), row.width(), row.height(), row.visual(), row.collapsed(),
                        row.createdAt(), row.manualSize()))
                .toList();
        List<BoardEdgeResponse> changedEdges = upsertEdges.stream()
                .map(row -> new BoardEdgeResponse(row.id(), boardId, row.fromShapeId(), row.toShapeId(),
                        row.label(), row.style(), row.color(), row.weight(), row.sortOrder(), row.side(),
                        row.createdAt()))
                .toList();
        long revision = boardService.bumpRevision(board);
        log.info("应用结构补丁：boardId={} 写入节点={} 写入连线={} 删除节点={} 删除连线={} revision={}",
                boardId, upsertShapes.size(), upsertEdges.size(), removeShapeIds.size(), removedEdgeIds.size(),
                revision);
        return new BoardMutationResponse(revision, changedShapes, changedEdges, removeShapeIds, removedEdgeIds);
    }

    private void validateEdgeEndpoint(UUID boardId, UUID endpointId, Set<UUID> upsertShapeIds,
            Set<UUID> removeShapeIds, Map<UUID, UUID> shapeOwners) {
        if (endpointId == null) {
            throw new IllegalArgumentException("连线缺少端点");
        }
        if (removeShapeIds.contains(endpointId)) {
            throw new IllegalArgumentException("连线端点已被删除：" + endpointId);
        }
        if (upsertShapeIds.contains(endpointId)) {
            return;
        }
        if (!boardId.equals(shapeOwners.get(endpointId))) {
            throw new IllegalArgumentException("连线端点不存在：" + endpointId);
        }
    }

    private List<ShapeRow> normalizeShapes(UUID boardId, List<PatchShape> inputs, Instant now) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<ShapeRow> rows = new ArrayList<>(inputs.size());
        for (PatchShape input : inputs) {
            if (input == null || input.id() == null) {
                throw new IllegalArgumentException("节点补丁缺少 id");
            }
            if (input.boardId() != null && !boardId.equals(input.boardId())) {
                throw new IllegalArgumentException("节点补丁画布不匹配：" + input.id());
            }
            if (input.title() == null || input.shape() == null || input.shape().isBlank()
                    || input.level() == null || input.x() == null || input.y() == null
                    || input.width() == null || input.height() == null) {
                throw new IllegalArgumentException("节点补丁字段不完整：" + input.id());
            }
            if (!Double.isFinite(input.x()) || !Double.isFinite(input.y())
                    || !Double.isFinite(input.width()) || !Double.isFinite(input.height())) {
                throw new IllegalArgumentException("节点补丁坐标无效：" + input.id());
            }
            String visualJson = input.visual() == null ? null : writeVisual(input.visual());
            rows.add(new ShapeRow(input.id(), input.title(), input.shape(), input.level(),
                    input.x(), input.y(), input.width(), input.height(), visualJson, input.visual(),
                    Boolean.TRUE.equals(input.collapsed()), Boolean.TRUE.equals(input.manualSize()),
                    input.createdAt() == null ? now : input.createdAt()));
        }
        return rows;
    }

    private List<EdgeRow> normalizeEdges(UUID boardId, List<PatchEdge> inputs, Instant now) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<EdgeRow> rows = new ArrayList<>(inputs.size());
        for (PatchEdge input : inputs) {
            if (input == null || input.id() == null) {
                throw new IllegalArgumentException("连线补丁缺少 id");
            }
            if (input.boardId() != null && !boardId.equals(input.boardId())) {
                throw new IllegalArgumentException("连线补丁画布不匹配：" + input.id());
            }
            if (input.fromShapeId() == null || input.toShapeId() == null) {
                throw new IllegalArgumentException("连线补丁缺少端点：" + input.id());
            }
            int weight = input.weight() == null ? 2 : input.weight();
            if (weight <= 0) {
                throw new IllegalArgumentException("连线粗细无效：" + input.id());
            }
            int sortOrder = input.sortOrder() == null ? 0 : Math.max(input.sortOrder(), 0);
            rows.add(new EdgeRow(input.id(), input.fromShapeId(), input.toShapeId(),
                    input.label(), input.style(), input.color(), weight, sortOrder, input.side(),
                    input.createdAt() == null ? now : input.createdAt()));
        }
        return rows;
    }

    private String writeVisual(Map<String, String> visual) {
        try {
            return objectMapper.writeValueAsString(visual);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("节点视觉属性格式不正确", exception);
        }
    }

    private Map<UUID, UUID> queryOwners(String table, List<UUID> ids) {
        Map<UUID, UUID> owners = new HashMap<>();
        for (int start = 0; start < ids.size(); start += QUERY_CHUNK_SIZE) {
            List<UUID> chunk = ids.subList(start, Math.min(start + QUERY_CHUNK_SIZE, ids.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            List<Object[]> rows = jdbcTemplate.query(
                    "select id, board_id from " + table + " where id in (" + placeholders + ")",
                    (rs, rowNum) -> new Object[] { rs.getString(1), rs.getString(2) },
                    chunk.toArray());
            for (Object[] row : rows) {
                owners.put(UUID.fromString((String) row[0]), UUID.fromString((String) row[1]));
            }
        }
        return owners;
    }

    private Set<UUID> queryIncidentEdgeIds(UUID boardId, List<UUID> shapeIds) {
        Set<UUID> result = new LinkedHashSet<>();
        if (shapeIds.isEmpty()) {
            return result;
        }
        for (int start = 0; start < shapeIds.size(); start += QUERY_CHUNK_SIZE) {
            List<UUID> chunk = shapeIds.subList(start, Math.min(start + QUERY_CHUNK_SIZE, shapeIds.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(boardId);
            args.addAll(chunk);
            args.addAll(chunk);
            List<String> rows = jdbcTemplate.query(
                    "select id from board_edges where board_id = ? and (from_shape_id in (" + placeholders
                            + ") or to_shape_id in (" + placeholders + "))",
                    (rs, rowNum) -> rs.getString(1),
                    args.toArray());
            for (String value : rows) {
                result.add(UUID.fromString(value));
            }
        }
        return result;
    }

    private void deleteEdges(UUID boardId, List<UUID> edgeIds) {
        if (edgeIds.isEmpty()) {
            return;
        }
        for (int start = 0; start < edgeIds.size(); start += QUERY_CHUNK_SIZE) {
            List<UUID> chunk = edgeIds.subList(start, Math.min(start + QUERY_CHUNK_SIZE, edgeIds.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(boardId);
            args.addAll(chunk);
            jdbcTemplate.update("delete from board_edges where board_id = ? and id in (" + placeholders + ")",
                    args.toArray());
        }
    }

    private void deleteShapes(UUID boardId, List<UUID> shapeIds) {
        if (shapeIds.isEmpty()) {
            return;
        }
        for (int start = 0; start < shapeIds.size(); start += QUERY_CHUNK_SIZE) {
            List<UUID> chunk = shapeIds.subList(start, Math.min(start + QUERY_CHUNK_SIZE, shapeIds.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(boardId);
            args.addAll(chunk);
            jdbcTemplate.update("delete from shapes where board_id = ? and id in (" + placeholders + ")",
                    args.toArray());
        }
    }

    private void upsertShapes(UUID boardId, List<ShapeRow> shapes, Map<UUID, UUID> owners, Instant now) {
        if (shapes.isEmpty()) {
            return;
        }
        Timestamp updatedAt = Timestamp.from(now);
        List<Object[]> updates = new ArrayList<>();
        List<Object[]> inserts = new ArrayList<>();
        for (ShapeRow row : shapes) {
            Timestamp createdAt = Timestamp.from(row.createdAt());
            if (boardId.equals(owners.get(row.id()))) {
                updates.add(new Object[] {
                        row.title(), row.shape(), row.level(), row.x(), row.y(), row.width(), row.height(),
                        row.visualJson(), row.collapsed(), row.manualSize(), createdAt, updatedAt,
                        boardId, row.id()
                });
            } else {
                inserts.add(new Object[] {
                        row.id(), boardId, row.title(), row.shape(), row.level(), row.x(), row.y(),
                        row.width(), row.height(), row.visualJson(), row.collapsed(), row.manualSize(),
                        createdAt, updatedAt
                });
            }
        }
        if (!updates.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    update shapes set title = ?, shape = ?, level = ?, x = ?, y = ?, width = ?, height = ?,
                                      visual_json = ?, collapsed = ?, manual_size = ?, created_at = ?, updated_at = ?
                    where board_id = ? and id = ?
                    """, updates);
        }
        if (!inserts.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    insert into shapes (id, board_id, title, shape, level, x, y, width, height,
                                        visual_json, collapsed, manual_size, created_at, updated_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, inserts);
        }
    }

    private void upsertEdges(UUID boardId, List<EdgeRow> edges, Map<UUID, UUID> owners, Instant now) {
        if (edges.isEmpty()) {
            return;
        }
        Timestamp updatedAt = Timestamp.from(now);
        List<Object[]> updates = new ArrayList<>();
        List<Object[]> inserts = new ArrayList<>();
        for (EdgeRow row : edges) {
            Timestamp createdAt = Timestamp.from(row.createdAt());
            if (boardId.equals(owners.get(row.id()))) {
                updates.add(new Object[] {
                        row.fromShapeId(), row.toShapeId(), row.label(), row.style(), row.color(), row.weight(),
                        row.sortOrder(), row.side(), createdAt, updatedAt, boardId, row.id()
                });
            } else {
                inserts.add(new Object[] {
                        row.id(), boardId, row.fromShapeId(), row.toShapeId(), row.label(), row.style(),
                        row.color(), row.weight(), row.sortOrder(), row.side(), createdAt, updatedAt
                });
            }
        }
        if (!updates.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    update board_edges set from_shape_id = ?, to_shape_id = ?, label = ?, style = ?, color = ?,
                                           weight = ?, sort_order = ?, side = ?, created_at = ?, updated_at = ?
                    where board_id = ? and id = ?
                    """, updates);
        }
        if (!inserts.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    insert into board_edges (id, board_id, from_shape_id, to_shape_id, label, style, color,
                                             weight, sort_order, side, created_at, updated_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, inserts);
        }
    }

    private List<UUID> uniqueIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<UUID> unique = new LinkedHashSet<>();
        for (UUID id : ids) {
            if (id == null) {
                throw new IllegalArgumentException("补丁 id 不能为空");
            }
            unique.add(id);
        }
        return new ArrayList<>(unique);
    }

    private record ShapeRow(UUID id, String title, String shape, int level, double x, double y,
            double width, double height, String visualJson, Map<String, String> visual,
            boolean collapsed, boolean manualSize, Instant createdAt) {
    }

    private record EdgeRow(UUID id, UUID fromShapeId, UUID toShapeId, String label, String style,
            String color, int weight, int sortOrder, String side, Instant createdAt) {
    }
}
