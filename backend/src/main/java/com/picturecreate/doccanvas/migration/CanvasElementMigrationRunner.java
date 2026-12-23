package com.picturecreate.doccanvas.migration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;

/**
 * 一次性把旧版完整 tldraw 快照中的自由元素/绑定迁移到规范化表。
 * 快照表只作为迁移输入：每条快照处理完成（无论是否迁移）后立即删除，避免下次启动重复处理。
 */
@Component
public class CanvasElementMigrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CanvasElementMigrationRunner.class);
    private static final Pattern ASSET_URL_PATTERN = Pattern.compile("/assets/([0-9a-f-]{36})/content", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbcTemplate;
    private final BoardRepository boardRepository;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final AssetRepository assetRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public CanvasElementMigrationRunner(JdbcTemplate jdbcTemplate, BoardRepository boardRepository,
            ShapeRepository shapeRepository,
            BoardEdgeRepository edgeRepository, AssetRepository assetRepository,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository,
            ObjectMapper objectMapper, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.boardRepository = boardRepository;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.assetRepository = assetRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 逐个画布在独立事务里迁移：写入元素/绑定与删除快照行同一事务提交。
     * 迁移失败时事务回滚并保留快照行，下次启动会重试，避免旧数据丢失。
     */
    @Override
    public void run(ApplicationArguments args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select board_id, snapshot_json from board_snapshots");
        for (Map<String, Object> row : rows) {
            UUID boardId = null;
            try {
                boardId = toUuid(row.get("board_id"));
                if (boardId == null) {
                    continue;
                }
                Object snapshotJson = row.get("snapshot_json");
                UUID targetBoardId = boardId;
                transactionTemplate.executeWithoutResult(status -> {
                    try {
                        migrate(targetBoardId, snapshotJson == null ? null : snapshotJson.toString());
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception.getMessage(), exception);
                    }
                    // 只有迁移成功才删除旧快照行；失败时随事务回滚保留，等待下次启动重试
                    jdbcTemplate.update("delete from board_snapshots where board_id = ?", targetBoardId);
                });
            } catch (Exception exception) {
                log.warn("迁移旧快照自由元素失败，已保留快照待下次重试：boardId={} error={}", boardId,
                        exception.getMessage());
            }
        }
    }

    private UUID toUuid(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof UUID uuid) {
            return uuid;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : UUID.fromString(text);
    }

    private void migrate(UUID boardId, String snapshotJson) throws Exception {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return;
        }
        if (elementRepository.existsByBoardId(boardId) || bindingRepository.existsByBoardId(boardId)) {
            return;
        }
        JsonNode root = objectMapper.readTree(snapshotJson);
        JsonNode records = root.path("records");
        if (!records.isArray()) {
            return;
        }
        Set<String> structuredShapeIds = new HashSet<>();
        for (Shape shape : shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)) {
            structuredShapeIds.add("shape:" + shape.getId());
        }
        Set<String> structuredEdgeIds = new HashSet<>();
        for (BoardEdge edge : edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId)) {
            structuredEdgeIds.add("shape:" + edge.getId());
        }
        Board board = boardRepository.findById(boardId).orElse(null);
        if (board == null) {
            return;
        }
        Set<String> assetIds = new HashSet<>();
        for (Asset asset : assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, board.getOwnerId())) {
            assetIds.add(asset.getId().toString());
        }
        Map<String, String> snapshotAssetFileIds = new HashMap<>();
        for (JsonNode record : records) {
            if (!"asset".equals(record.path("typeName").asText())) {
                continue;
            }
            String id = record.path("id").asText("");
            String fileId = record.path("meta").path("fileId").asText("");
            if (!fileId.isBlank()) {
                snapshotAssetFileIds.put(id, fileId);
                continue;
            }
            Matcher matcher = ASSET_URL_PATTERN.matcher(record.path("props").path("src").asText(""));
            if (matcher.find()) {
                snapshotAssetFileIds.put(id, matcher.group(1));
            }
        }

        List<BoardCanvasElement> elements = new ArrayList<>();
        List<BoardCanvasBinding> bindings = new ArrayList<>();
        for (JsonNode record : records) {
            String typeName = record.path("typeName").asText();
            if ("shape".equals(typeName)) {
                String id = record.path("id").asText("");
                if (id.isBlank() || structuredShapeIds.contains(id) || structuredEdgeIds.contains(id)) {
                    continue;
                }
                String type = record.path("type").asText("");
                if (type.isBlank()) {
                    continue;
                }
                UUID assetId = null;
                if ("image".equals(type)) {
                    assetId = resolveAssetId(record, assetIds, snapshotAssetFileIds);
                }
                JsonNode props = record.path("props");
                Double x = record.path("x").isNumber() ? record.path("x").asDouble() : null;
                Double y = record.path("y").isNumber() ? record.path("y").asDouble() : null;
                Double width = props.path("w").isNumber() ? props.path("w").asDouble() : null;
                Double height = props.path("h").isNumber() ? props.path("h").asDouble() : null;
                elements.add(new BoardCanvasElement(boardId, id, type, objectMapper.writeValueAsString(record),
                        x, y, width, height, assetId));
            } else if ("binding".equals(typeName)) {
                String id = record.path("id").asText("");
                String fromId = record.path("fromId").asText("");
                if (id.isBlank() || fromId.isBlank() || structuredEdgeIds.contains(fromId)
                        || structuredShapeIds.contains(fromId)) {
                    continue;
                }
                String type = record.path("type").asText("");
                if (type.isBlank()) {
                    continue;
                }
                bindings.add(new BoardCanvasBinding(boardId, id, type, objectMapper.writeValueAsString(record)));
            }
        }
        if (elements.isEmpty() && bindings.isEmpty()) {
            return;
        }
        if (!elements.isEmpty()) {
            elementRepository.saveAll(elements);
        }
        if (!bindings.isEmpty()) {
            bindingRepository.saveAll(bindings);
        }
        log.info("旧快照自由元素已迁移：boardId={} elements={} bindings={}", boardId, elements.size(), bindings.size());
    }

    private UUID resolveAssetId(JsonNode record, Set<String> assetIds, Map<String, String> snapshotAssetFileIds) {
        String rawId = record.path("id").asText("").replaceFirst("^shape:", "");
        if (assetIds.contains(rawId)) {
            return UUID.fromString(rawId);
        }
        String tldrawAssetId = record.path("props").path("assetId").asText("");
        String fileId = snapshotAssetFileIds.get(tldrawAssetId);
        if (fileId == null || fileId.isBlank()) {
            Matcher matcher = ASSET_URL_PATTERN.matcher(record.path("props").path("url").asText(""));
            if (matcher.find()) {
                fileId = matcher.group(1);
            }
        }
        if (fileId != null && assetIds.contains(fileId)) {
            return UUID.fromString(fileId);
        }
        return null;
    }
}
