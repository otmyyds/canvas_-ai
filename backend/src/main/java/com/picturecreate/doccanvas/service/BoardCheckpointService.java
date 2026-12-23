package com.picturecreate.doccanvas.service;

import org.springframework.context.annotation.Profile;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.BoardCheckpoint;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardCheckpointRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;

/**
 * 计划级画布检查点：执行计划前抓取 shapes/edges/assets 与规范化自由元素/绑定，
 * 失败或中断时按原始 id 重建。
 *
 * 恢复必须走 JDBC：实体主键是 @GeneratedValue，JPA 对带 id 的对象执行 merge 会重新生成 id，
 * 而前端 tldraw 元素 id 就是 createShapeId(后端 id)，id 变了快照与数据库就对不上。
 */
@Profile("!lite")
@Service
public class BoardCheckpointService {

    private static final Logger log = LoggerFactory.getLogger(BoardCheckpointService.class);

    private final BoardCheckpointRepository checkpointRepository;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final AssetRepository assetRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final BoardService boardService;
    private final BoardRevisionService revisionService;

    /** 画布过大时拒绝 AI 计划，避免检查点 JSON 和恢复过程耗尽内存/数据库 */
    @Value("${app.ai.checkpoint.max-board-nodes:5000}")
    private int maxBoardNodes;
    @Value("${app.ai.checkpoint.max-bytes:33554432}")
    private long maxBytes;

    public BoardCheckpointService(BoardCheckpointRepository checkpointRepository,
            ShapeRepository shapeRepository, BoardEdgeRepository edgeRepository,
            AssetRepository assetRepository,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository,
            JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, BoardService boardService,
            BoardRevisionService revisionService) {
        this.checkpointRepository = checkpointRepository;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.assetRepository = assetRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.boardService = boardService;
        this.revisionService = revisionService;
    }

    /** 抓取计划开始前的画布状态；必须在任何步骤执行之前调用 */
    @Transactional
    public void capture(AiTask task) {
        UUID boardId = task.getBoardId();
        // 先锁画布行，保证抓取到的是一致状态，并与 AI 写入/用户编辑串行
        boardService.lockOwned(boardId, task.getOwnerId());
        List<Shape> shapes = shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<BoardEdge> edges = edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId);
        List<Asset> assets = assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId,
                task.getOwnerId());
        List<BoardCanvasElement> elements = elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<BoardCanvasBinding> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        if (shapes.size() + edges.size() > maxBoardNodes) {
            throw new IllegalStateException("画布节点/连线过多（" + (shapes.size() + edges.size())
                    + "），超过 AI 检查点上限 " + maxBoardNodes + "；请拆分画布后再执行 AI 任务");
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("shapes", shapes.stream().map(this::shapeRow).toList());
        state.put("edges", edges.stream().map(this::edgeRow).toList());
        state.put("assets", assets.stream().map(this::assetRow).toList());
        state.put("elements", elements.stream().map(this::elementRow).toList());
        state.put("bindings", bindings.stream().map(this::bindingRow).toList());
        try {
            String json = objectMapper.writeValueAsString(state);
            if (json.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
                throw new IllegalStateException("画布检查点超过 " + (maxBytes / 1024 / 1024)
                        + "MB，已拒绝 AI 任务，避免占用过多内存");
            }
            checkpointRepository.save(new BoardCheckpoint(boardId, task.getId(), json));
        } catch (Exception exception) {
            throw new IllegalStateException("保存画布检查点失败：" + exception.getMessage(), exception);
        }
        log.info("画布检查点已保存：taskId={} boardId={} 节点={} 连线={} 资产={} 自由元素={} 绑定={}",
                task.getId(), boardId, shapes.size(), edges.size(), assets.size(), elements.size(), bindings.size());
    }

    /** 按检查点重建画布；没有检查点返回 false。调用方负责在失败时记录日志 */
    @Transactional
    public boolean restore(AiTask task) {
        Optional<BoardCheckpoint> found = checkpointRepository.findByTaskId(task.getId());
        if (found.isEmpty()) {
            return false;
        }
        JsonNode state;
        try {
            state = objectMapper.readTree(found.get().getStateJson());
        } catch (Exception exception) {
            throw new IllegalStateException("解析画布检查点失败：" + exception.getMessage(), exception);
        }
        UUID boardId = task.getBoardId();
        var board = boardService.lockOwned(boardId, task.getOwnerId());
        jdbcTemplate.update("delete from board_edges where board_id = ?", boardId);
        jdbcTemplate.update("delete from shapes where board_id = ?", boardId);
        jdbcTemplate.update("delete from board_canvas_elements where board_id = ?", boardId);
        jdbcTemplate.update("delete from board_canvas_bindings where board_id = ?", boardId);
        jdbcTemplate.update("delete from assets where board_id = ?", boardId);
        int shapes = insertShapes(state.path("shapes"));
        int edges = insertEdges(state.path("edges"));
        int assets = insertAssets(state.path("assets"));
        int elements = insertElements(state.path("elements"));
        int bindings = insertBindings(state.path("bindings"));
        // 恢复改变了画布内容，必须递增 revision，让前端感知并刷新
        revisionService.bump(board);
        log.info("画布已按检查点恢复：taskId={} boardId={} 节点={} 连线={} 资产={} 自由元素={} 绑定={} revision={}",
                task.getId(), boardId, shapes, edges, assets, elements, bindings, board.getRevision());
        return true;
    }

    /** 删除检查点；计划成功、失败、中断收尾后都要删除 */
    @Transactional
    public void delete(UUID taskId) {
        checkpointRepository.deleteByTaskId(taskId);
    }

    private Map<String, Object> shapeRow(Shape shape) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", shape.getId().toString());
        row.put("boardId", shape.getBoardId().toString());
        row.put("title", shape.getTitle());
        row.put("shape", shape.getShape());
        row.put("level", shape.getLevel());
        row.put("x", shape.getX());
        row.put("y", shape.getY());
        row.put("width", shape.getWidth());
        row.put("height", shape.getHeight());
        row.put("visualJson", shape.getVisualJson());
        row.put("collapsed", shape.isCollapsed());
        row.put("manualSize", shape.isManualSize());
        row.put("createdAt", shape.getCreatedAt().toString());
        row.put("updatedAt", shape.getUpdatedAt().toString());
        return row;
    }

    private Map<String, Object> edgeRow(BoardEdge edge) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", edge.getId().toString());
        row.put("boardId", edge.getBoardId().toString());
        row.put("fromShapeId", edge.getFromShapeId().toString());
        row.put("toShapeId", edge.getToShapeId().toString());
        row.put("label", edge.getLabel());
        row.put("style", edge.getStyle());
        row.put("color", edge.getColor());
        row.put("weight", edge.getWeight());
        row.put("sortOrder", edge.getSortOrder());
        row.put("side", edge.getSide());
        row.put("createdAt", edge.getCreatedAt().toString());
        row.put("updatedAt", edge.getUpdatedAt().toString());
        return row;
    }

    private Map<String, Object> assetRow(Asset asset) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", asset.getId().toString());
        row.put("ownerId", asset.getOwnerId().toString());
        row.put("boardId", asset.getBoardId().toString());
        row.put("sourceTaskId", asset.getSourceTaskId() == null ? null : asset.getSourceTaskId().toString());
        row.put("storageBucket", asset.getStorageBucket());
        row.put("storageKey", asset.getStorageKey());
        row.put("mimeType", asset.getMimeType());
        row.put("size", asset.getSize());
        row.put("width", asset.getWidth());
        row.put("height", asset.getHeight());
        row.put("checksum", asset.getChecksum());
        row.put("createdAt", asset.getCreatedAt().toString());
        row.put("updatedAt", asset.getUpdatedAt().toString());
        return row;
    }

    private Map<String, Object> elementRow(BoardCanvasElement element) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", element.getId().toString());
        row.put("boardId", element.getBoardId().toString());
        row.put("elementId", element.getElementId());
        row.put("elementType", element.getElementType());
        row.put("recordJson", element.getRecordJson());
        row.put("x", element.getX());
        row.put("y", element.getY());
        row.put("width", element.getWidth());
        row.put("height", element.getHeight());
        row.put("assetId", element.getAssetId() == null ? null : element.getAssetId().toString());
        row.put("version", element.getVersion());
        row.put("createdAt", element.getCreatedAt().toString());
        row.put("updatedAt", element.getUpdatedAt().toString());
        return row;
    }

    private Map<String, Object> bindingRow(BoardCanvasBinding binding) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", binding.getId().toString());
        row.put("boardId", binding.getBoardId().toString());
        row.put("bindingId", binding.getBindingId());
        row.put("bindingType", binding.getBindingType());
        row.put("recordJson", binding.getRecordJson());
        row.put("version", binding.getVersion());
        row.put("createdAt", binding.getCreatedAt().toString());
        row.put("updatedAt", binding.getUpdatedAt().toString());
        return row;
    }

    private int insertShapes(JsonNode rows) {
        String sql = """
                insert into shapes (id, board_id, title, shape, level, x, y, width, height,
                                    visual_json, collapsed, manual_size, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        List<Object[]> batch = new ArrayList<>();
        for (JsonNode row : rows) {
            batch.add(new Object[] {
                    uuid(row, "id"), uuid(row, "boardId"), text(row, "title"), text(row, "shape"),
                    row.path("level").asInt(), row.path("x").asDouble(), row.path("y").asDouble(),
                    row.path("width").asDouble(), row.path("height").asDouble(),
                    text(row, "visualJson"), row.path("collapsed").asBoolean(),
                    row.path("manualSize").asBoolean(),
                    timestamp(row, "createdAt"), timestamp(row, "updatedAt")
            });
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
        }
        return batch.size();
    }

    private int insertElements(JsonNode rows) {
        String sql = """
                insert into board_canvas_elements (id, board_id, element_id, element_type, record_json,
                                                   x, y, width, height, asset_id, version, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        List<Object[]> batch = new ArrayList<>();
        for (JsonNode row : rows) {
            batch.add(new Object[] {
                    uuid(row, "id"), uuid(row, "boardId"), text(row, "elementId"), text(row, "elementType"),
                    text(row, "recordJson"), doubleValue(row, "x"), doubleValue(row, "y"),
                    doubleValue(row, "width"), doubleValue(row, "height"), uuid(row, "assetId"),
                    row.path("version").asInt(1), timestamp(row, "createdAt"), timestamp(row, "updatedAt")
            });
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
        }
        return batch.size();
    }

    private int insertBindings(JsonNode rows) {
        String sql = """
                insert into board_canvas_bindings (id, board_id, binding_id, binding_type, record_json,
                                                   version, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        List<Object[]> batch = new ArrayList<>();
        for (JsonNode row : rows) {
            batch.add(new Object[] {
                    uuid(row, "id"), uuid(row, "boardId"), text(row, "bindingId"), text(row, "bindingType"),
                    text(row, "recordJson"), row.path("version").asInt(1),
                    timestamp(row, "createdAt"), timestamp(row, "updatedAt")
            });
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
        }
        return batch.size();
    }

    private int insertEdges(JsonNode rows) {
        String sql = """
                insert into board_edges (id, board_id, from_shape_id, to_shape_id, label, style, color, weight,
                                         sort_order, side, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        List<Object[]> batch = new ArrayList<>();
        for (JsonNode row : rows) {
            batch.add(new Object[] {
                    uuid(row, "id"), uuid(row, "boardId"), uuid(row, "fromShapeId"), uuid(row, "toShapeId"),
                    text(row, "label"), text(row, "style"), text(row, "color"), row.path("weight").asInt(),
                    row.path("sortOrder").asInt(), text(row, "side"),
                    timestamp(row, "createdAt"), timestamp(row, "updatedAt")
            });
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
        }
        return batch.size();
    }

    private int insertAssets(JsonNode rows) {
        String sql = """
                insert into assets (id, owner_id, board_id, source_task_id, storage_bucket, storage_key,
                                    mime_type, size, width, height, checksum, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        List<Object[]> batch = new ArrayList<>();
        for (JsonNode row : rows) {
            batch.add(new Object[] {
                    uuid(row, "id"), uuid(row, "ownerId"), uuid(row, "boardId"), uuid(row, "sourceTaskId"),
                    text(row, "storageBucket"), text(row, "storageKey"), text(row, "mimeType"),
                    row.path("size").asLong(), integer(row, "width"), integer(row, "height"),
                    text(row, "checksum"), timestamp(row, "createdAt"), timestamp(row, "updatedAt")
            });
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
        }
        return batch.size();
    }

    private UUID uuid(JsonNode row, String field) {
        String value = text(row, field);
        return value == null || value.isBlank() ? null : UUID.fromString(value);
    }

    private String text(JsonNode row, String field) {
        JsonNode value = row.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private Double doubleValue(JsonNode row, String field) {
        JsonNode value = row.get(field);
        return value == null || value.isNull() ? null : value.asDouble();
    }

    private Integer integer(JsonNode row, String field) {
        JsonNode value = row.get(field);
        return value == null || value.isNull() ? null : value.asInt();
    }

    private Timestamp timestamp(JsonNode row, String field) {
        String value = text(row, field);
        return value == null || value.isBlank() ? null : Timestamp.from(Instant.parse(value));
    }
}
