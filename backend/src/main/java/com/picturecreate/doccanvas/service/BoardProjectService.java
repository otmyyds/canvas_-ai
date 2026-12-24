package com.picturecreate.doccanvas.service;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.picturecreate.doccanvas.api.dto.ProjectDtos;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectAsset;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectBoard;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectCamera;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectCanvas;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectEdge;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectExportRequest;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectFile;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectGraph;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectImportResponse;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectShape;
import com.picturecreate.doccanvas.common.ImageDecoder;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.BoardLayoutStyle;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObject;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;

/**
 * 项目文件 .doccanvas.json 导出与导入。
 *
 * 导出：锁住画布行，按当前 revision 从规范化表生成一致文件；编辑页快照不再参与。
 * 导入：校验格式/版本/图与画布一致性/图片限制，事务内重建全部数据并重映射所有 ID。
 */
@Service
public class BoardProjectService {

    private static final Logger log = LoggerFactory.getLogger(BoardProjectService.class);
    private static final int MAX_TLDRAW_RECORD_LENGTH = 4 * 1024 * 1024;
    private static final int MAX_GRAPH_SHAPES = 50_000;
    private static final int MAX_GRAPH_EDGES = 50_000;
    private static final int MAX_CANVAS_RECORDS = 100_000;

    private final BoardRepository boardRepository;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final AssetRepository assetRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final ObjectStorageService objectStorageService;
    private final BoardEditingGuard editingGuard;
    private final ObjectMapper objectMapper;
    private final BoardRevisionService revisionService;

    @Value("${app.version:1.0.0}")
    private String appVersion;
    @Value("${app.export.project-max-images:10}")
    private int projectMaxImages;
    @Value("${app.export.project-max-bytes:83886080}")
    private long projectMaxBytes;
    @Value("${app.export.project-max-image-bytes:5242880}")
    private long projectMaxImageBytes;

    public BoardProjectService(BoardRepository boardRepository, ShapeRepository shapeRepository,
            BoardEdgeRepository edgeRepository, AssetRepository assetRepository,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository,
            ObjectStorageService objectStorageService,
            BoardEditingGuard editingGuard, ObjectMapper objectMapper, BoardRevisionService revisionService) {
        this.boardRepository = boardRepository;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.assetRepository = assetRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.objectStorageService = objectStorageService;
        this.editingGuard = editingGuard;
        this.objectMapper = objectMapper;
        this.revisionService = revisionService;
    }

    /** 导出项目文件：锁住画布行，保证图/自由元素/图片来自同一个 revision */
    @Transactional
    public ProjectFile export(UUID boardId, CurrentUser user, ProjectExportRequest request) {
        Board board = boardRepository.findByIdAndOwnerIdForUpdate(boardId, user.id())
                .orElseThrow(() -> new NotFoundException("画布不存在"));
        Long expectedRevision = request == null ? null : request.expectedRevision();
        if (expectedRevision != null && expectedRevision != board.getRevision()) {
            throw new IllegalStateException("画布内容已更新，请重新导出");
        }
        ProjectCamera camera = normalizeCamera(request == null ? null : request.camera());

        List<Shape> shapes = shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<BoardEdge> edges = edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId);
        List<BoardCanvasElement> elements = elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<BoardCanvasBinding> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<Asset> assets = assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, user.id());
        Map<UUID, Asset> assetById = new LinkedHashMap<>();
        for (Asset asset : assets) {
            assetById.put(asset.getId(), asset);
        }

        ParsedElementRecords parsed = parseExportRecords(elements, bindings);
        // 按图片元素统计（一个元素算一个），而不是按 assets 表历史文件数
        int imageCount = countImageElements(elements);
        if (imageCount > projectMaxImages) {
            throw new IllegalArgumentException("当前画布有 " + imageCount + " 个图片元素，超过项目 JSON 导出上限 "
                    + projectMaxImages + " 个，图片数量超限，无法导出");
        }
        Set<UUID> usedAssetIds = new LinkedHashSet<>();
        for (BoardCanvasElement element : elements) {
            String elementId = element.getElementId();
            JsonNode record = parsed.recordsById().get(elementId);
            if (record == null) {
                throw new IllegalArgumentException("画布元素记录损坏，无法导出项目文件");
            }
            if (!"image".equals(record.path("type").asText())) {
                continue;
            }
            UUID assetId = element.getAssetId();
            if (assetId == null) {
                assetId = parsed.imageAssetByElement().get(elementId);
            }
            if (assetId == null || !assetById.containsKey(assetId)) {
                throw new IllegalArgumentException("图片元素引用了不存在的资产，无法导出项目文件");
            }
            usedAssetIds.add(assetId);
        }

        Map<UUID, String> idAlias = new LinkedHashMap<>();
        long nextSeq = 0L;
        for (Shape shape : shapes) {
            idAlias.put(shape.getId(), Long.toString(++nextSeq));
        }
        for (BoardEdge edge : edges) {
            idAlias.put(edge.getId(), Long.toString(++nextSeq));
        }
        Map<UUID, String> assetAlias = new LinkedHashMap<>();
        for (UUID assetId : usedAssetIds) {
            assetAlias.put(assetId, Long.toString(++nextSeq));
        }

        List<ProjectAsset> projectAssets = new ArrayList<>();
        List<ObjectNode> assetRecords = new ArrayList<>();
        for (UUID assetId : usedAssetIds) {
            String alias = assetAlias.get(assetId);
            Asset asset = assetById.get(assetId);
            StoredObjectContent content;
            try {
                content = objectStorageService.get(asset.getStorageKey());
            } catch (Exception exception) {
                throw new IllegalArgumentException("图片资产文件缺失，无法导出项目文件：" + assetId);
            }
            Integer width = asset.getWidth();
            Integer height = asset.getHeight();
            String data = Base64.getEncoder().encodeToString(content.bytes());
            projectAssets.add(new ProjectAsset(alias, asset.getMimeType(), width, height, data));
            ObjectNode assetRecord = objectMapper.createObjectNode();
            assetRecord.put("typeName", "asset");
            assetRecord.put("id", "asset:" + alias);
            assetRecord.put("type", "image");
            assetRecord.put("version", 1);
            ObjectNode assetProps = objectMapper.createObjectNode();
            assetProps.put("name", alias);
            assetProps.put("src", "asset://" + alias);
            assetProps.put("w", width == null ? 512 : width);
            assetProps.put("h", height == null ? 512 : height);
            assetProps.put("mimeType", asset.getMimeType());
            assetProps.put("isAnimated", false);
            assetRecord.set("props", assetProps);
            assetRecord.set("meta", objectMapper.createObjectNode());
            assetRecords.add(assetRecord);
        }

        List<JsonNode> canvasRecords = new ArrayList<>();
        for (BoardCanvasElement element : elements) {
            JsonNode record = parsed.recordsById().get(element.getElementId());
            ObjectNode copy = (ObjectNode) record.deepCopy();
            if ("image".equals(record.path("type").asText())) {
                UUID assetId = element.getAssetId() != null ? element.getAssetId()
                        : parsed.imageAssetByElement().get(element.getElementId());
                ObjectNode props = ensureObject(copy, "props");
                props.put("assetId", "asset:" + assetAlias.get(assetId));
                props.put("url", "asset://" + assetAlias.get(assetId));
            }
            canvasRecords.add(copy);
        }
        for (BoardCanvasBinding binding : bindings) {
            JsonNode record = parsed.bindingsById().get(binding.getBindingId());
            if (record != null) {
                canvasRecords.add(record.deepCopy());
            }
        }
        canvasRecords.addAll(assetRecords);
        remapExportShapeReferences(canvasRecords, idAlias);

        List<ProjectShape> projectShapes = new ArrayList<>();
        for (Shape shape : shapes) {
            projectShapes.add(new ProjectShape(idAlias.get(shape.getId()), shape.getTitle(), shape.getShape(), shape.getLevel(),
                    shape.getX(), shape.getY(), shape.getWidth(), shape.getHeight(), readVisual(shape.getVisualJson()),
                    shape.isCollapsed(), shape.isManualSize()));
        }
        List<ProjectEdge> projectEdges = new ArrayList<>();
        for (BoardEdge edge : edges) {
            projectEdges.add(new ProjectEdge(idAlias.get(edge.getId()), idAlias.get(edge.getFromShapeId()), idAlias.get(edge.getToShapeId()), edge.getLabel(),
                    edge.getStyle(), edge.getColor(), edge.getWeight(), edge.getSortOrder(), edge.getSide()));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        ProjectBoard projectBoard = new ProjectBoard(board.getTitle(), board.getLayoutStyle().name(),
                remapExportRadialLayout(board.getRadialLayoutJson(), idAlias), camera);
        log.info("项目文件导出：boardId={} revision={} shapes={} edges={} elements={} bindings={} images={}",
                boardId, board.getRevision(), shapes.size(), edges.size(), elements.size(), bindings.size(),
                imageCount);
        return new ProjectFile(ProjectDtos.FORMAT, ProjectDtos.VERSION, appVersion, "0", board.getRevision(),
                Instant.now(), projectBoard, new ProjectGraph(projectShapes, projectEdges),
                new ProjectCanvas(1, schema, canvasRecords), projectAssets);
    }

    /**
     * 自由元素 id 改为 shape:f1..、绑定 id 改为 binding:b1..；
     * 同时把 parentId、fromId、toId 中对自由元素或结构化节点/连线的引用一并映射，确保文件内不暴露任何真实 UUID。
     */
    private void remapExportShapeReferences(List<JsonNode> records, Map<UUID, String> idAlias) {
        Map<String, String> recordAlias = new LinkedHashMap<>();
        int freeSeq = 0;
        int bindingSeq = 0;
        for (JsonNode record : records) {
            String typeName = record.path("typeName").asText("shape");
            String id = record.path("id").asText("");
            if (id.isBlank()) {
                continue;
            }
            if ("binding".equals(typeName)) {
                recordAlias.put(id, "binding:b" + (++bindingSeq));
            } else if ("shape".equals(typeName)) {
                recordAlias.put(id, "shape:f" + (++freeSeq));
            }
        }

        for (JsonNode record : records) {
            if (!(record instanceof ObjectNode obj)) {
                continue;
            }
            String oldId = obj.path("id").asText("");
            String mappedId = recordAlias.get(oldId);
            if (mappedId != null) {
                obj.put("id", mappedId);
            }
            for (String field : List.of("parentId", "fromId", "toId")) {
                JsonNode value = obj.get(field);
                if (value == null || !value.isTextual()) {
                    continue;
                }
                String text = value.asText();
                String mappedRef = recordAlias.get(text);
                if (mappedRef != null) {
                    obj.put(field, mappedRef);
                } else if (text.startsWith("shape:")) {
                    try {
                        UUID oldUuid = UUID.fromString(text.substring("shape:".length()));
                        String alias = idAlias.get(oldUuid);
                        if (alias != null) {
                            obj.put(field, "shape:" + alias);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // 非 UUID 引用保持原样
                    }
                }
            }
        }
    }

    /** 将树形图位置记忆 JSON 中的节点 id 替换为序号，避免导出真实节点 UUID */
    private String remapExportRadialLayout(String oldJson, Map<UUID, String> idAlias) {
        if (oldJson == null || oldJson.isBlank()) {
            return oldJson;
        }
        try {
            JsonNode root = objectMapper.readTree(oldJson);
            if (!(root instanceof ObjectNode obj)) {
                return null;
            }
            // signature 由全部真实节点/连线 UUID 拼接而成，且导入时会按新 id 重新计算，导出直接省略
            obj.remove("signature");
            JsonNode nodes = obj.get("nodes");
            if (nodes != null && nodes.isArray()) {
                for (JsonNode node : nodes) {
                    if (node instanceof ObjectNode nodeObj) {
                        String idText = nodeObj.path("id").asText("");
                        try {
                            String alias = idAlias.get(UUID.fromString(idText));
                            if (alias != null) {
                                nodeObj.put("id", alias);
                            }
                        } catch (IllegalArgumentException ignored) {
                            // 非 UUID 节点 id 保持原样
                        }
                    }
                }
            }
            return objectMapper.writeValueAsString(obj);
        } catch (Exception exception) {
            log.warn("导出时替换 radialLayout 节点序号失败，已省略记忆布局: {}", exception.getMessage());
            return null;
        }
    }

    /** 导入为新画布：生成新 board，不覆盖任何已有内容 */
    @Transactional
    public ProjectImportResponse importAsNew(CurrentUser user, byte[] body, String titleOverride) {
        ValidatedProject project = parse(body);
        String baseTitle = titleOverride == null || titleOverride.isBlank()
                ? project.file().board().title()
                : titleOverride;
        String title = uniqueTitle(user.id(), normalizeTitle(baseTitle, "导入画布"));
        Board board = boardRepository.save(new Board(user.id(), title));
        ContentMaps maps = writeContent(board, user, project);
        applyBoardMeta(board, project, maps);
        revisionService.bump(board);
        boardRepository.save(board);
        log.info("项目文件导入为新画布：boardId={} title={} revision={} shapes={} edges={} elements={} assets={}",
                board.getId(), board.getTitle(), board.getRevision(), project.file().graph().shapes().size(),
                project.file().graph().edges().size(), project.freeShapeIds().size(), project.assets().size());
        return new ProjectImportResponse(board.getId(), board.getRevision(), board.getTitle(),
                project.camera(), board.getLayoutStyle().name());
    }

    /** 覆盖当前画布：保留画布 id 和标题，先校验 revision 与编辑锁，事务内整体替换 */
    @Transactional
    public ProjectImportResponse importOverwrite(UUID boardId, CurrentUser user, long expectedRevision, byte[] body) {
        ValidatedProject project = parse(body);
        Board locked = boardRepository.findByIdAndOwnerIdForUpdate(boardId, user.id())
                .orElseThrow(() -> new NotFoundException("画布不存在"));
        editingGuard.assertEditable(boardId);
        if (locked.getRevision() != expectedRevision) {
            throw new IllegalStateException("画布内容已更新，请重新确认导入");
        }
        List<Asset> oldAssets = assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, user.id());
        List<String> oldAssetKeys = oldAssets.stream().map(Asset::getStorageKey).toList();
        String oldCoverKey = locked.getCoverKey();

        assetRepository.deleteAll(oldAssets);
        shapeRepository.deleteByBoardId(boardId);
        edgeRepository.deleteByBoardId(boardId);
        elementRepository.deleteByBoardId(boardId);
        bindingRepository.deleteByBoardId(boardId);

        Board board = boardRepository.findByIdForUpdate(boardId).orElseThrow(() -> new NotFoundException("画布不存在"));
        board.clearCover();
        ContentMaps maps = writeContent(board, user, project);
        applyBoardMeta(board, project, maps);
        revisionService.bump(board);
        boardRepository.save(board);

        // 旧资产和封面文件只能在事务提交后清理；提交前任何失败都由数据库回滚恢复旧内容
        registerAfterCommit(() -> {
            purgeKeys(oldAssetKeys);
            try {
                objectStorageService.deletePrefix("covers/" + boardId + "/");
            } catch (Exception exception) {
                log.warn("清理覆盖导入前的封面文件失败：boardId={} oldCover={} error={}", boardId,
                        oldCoverKey != null, exception.getMessage());
            }
        });
        log.info("项目文件覆盖导入：boardId={} revision={} shapes={} edges={} elements={} assets={}",
                boardId, board.getRevision(), project.file().graph().shapes().size(),
                project.file().graph().edges().size(), project.freeShapeIds().size(), project.assets().size());
        return new ProjectImportResponse(boardId, board.getRevision(), board.getTitle(),
                project.camera(), board.getLayoutStyle().name());
    }

    // ===== 导出辅助 =====

    private ProjectCamera normalizeCamera(ProjectCamera camera) {
        if (camera == null) {
            return new ProjectCamera(0.0, 0.0, 1.0);
        }
        if (camera.x() == null || camera.y() == null || camera.z() == null
                || !Double.isFinite(camera.x()) || !Double.isFinite(camera.y()) || !Double.isFinite(camera.z())
                || camera.z() <= 0) {
            throw new IllegalArgumentException("相机参数不正确");
        }
        return camera;
    }

    private int countImageElements(List<BoardCanvasElement> elements) {
        int count = 0;
        for (BoardCanvasElement element : elements) {
            if ("image".equals(element.getElementType())) {
                count++;
                continue;
            }
            try {
                JsonNode record = objectMapper.readTree(element.getRecordJson());
                if ("image".equals(record.path("type").asText())) {
                    count++;
                }
            } catch (Exception exception) {
                // 后面 parseExportRecords 会给出明确错误
            }
        }
        return count;
    }

    private ParsedElementRecords parseExportRecords(List<BoardCanvasElement> elements,
            List<BoardCanvasBinding> bindings) {
        Map<String, JsonNode> recordsById = new LinkedHashMap<>();
        Map<String, JsonNode> bindingsById = new LinkedHashMap<>();
        Map<String, UUID> imageAssetByElement = new LinkedHashMap<>();
        for (BoardCanvasElement element : elements) {
            JsonNode record;
            try {
                record = objectMapper.readTree(element.getRecordJson());
            } catch (Exception exception) {
                throw new IllegalArgumentException("画布元素记录损坏，无法导出项目文件：" + element.getElementId());
            }
            if (record == null || !record.isObject()) {
                throw new IllegalArgumentException("画布元素记录损坏，无法导出项目文件：" + element.getElementId());
            }
            recordsById.put(element.getElementId(), record);
            if ("image".equals(record.path("type").asText())) {
                String assetRef = record.path("props").path("assetId").asText("");
                if (assetRef.startsWith("asset:")) {
                    try {
                        imageAssetByElement.put(element.getElementId(),
                                UUID.fromString(assetRef.substring("asset:".length())));
                    } catch (IllegalArgumentException ignored) {
                        // 缺少合法资产引用时由导出流程给出明确错误
                    }
                }
            }
        }
        for (BoardCanvasBinding binding : bindings) {
            JsonNode record;
            try {
                record = objectMapper.readTree(binding.getRecordJson());
            } catch (Exception exception) {
                throw new IllegalArgumentException("画布绑定记录损坏，无法导出项目文件：" + binding.getBindingId());
            }
            if (record == null || !record.isObject()) {
                throw new IllegalArgumentException("画布绑定记录损坏，无法导出项目文件：" + binding.getBindingId());
            }
            bindingsById.put(binding.getBindingId(), record);
        }
        return new ParsedElementRecords(recordsById, bindingsById, imageAssetByElement);
    }

    private record ParsedElementRecords(
            Map<String, JsonNode> recordsById,
            Map<String, JsonNode> bindingsById,
            Map<String, UUID> imageAssetByElement) {
    }

    private ObjectNode ensureObject(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node != null && node.isObject()) {
            return (ObjectNode) node;
        }
        ObjectNode created = objectMapper.createObjectNode();
        parent.set(field, created);
        return created;
    }

    private Map<String, String> readVisual(String visualJson) {
        if (visualJson == null || visualJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(visualJson, new TypeReference<Map<String, String>>() {
            });
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    // ===== 导入解析与校验 =====

    private ValidatedProject parse(byte[] body) {
        if (body == null || body.length == 0) {
            throw new IllegalArgumentException("项目文件为空");
        }
        if (body.length > projectMaxBytes) {
            throw new IllegalArgumentException("项目文件不能超过 " + (projectMaxBytes / 1024 / 1024) + "MB");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalArgumentException("项目文件不是有效的 JSON");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("项目文件根节点必须是 JSON 对象");
        }
        if (!ProjectDtos.FORMAT.equals(root.path("format").asText())) {
            throw new IllegalArgumentException("项目文件格式不正确，需要 doc-canvas-project");
        }
        JsonNode versionNode = root.get("version");
        if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.asInt() != ProjectDtos.VERSION) {
            throw new IllegalArgumentException("不支持的项目文件版本，仅支持 version " + ProjectDtos.VERSION);
        }
        ProjectFile file;
        try {
            file = objectMapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .treeToValue(root, ProjectFile.class);
        } catch (Exception exception) {
            throw new IllegalArgumentException("项目文件字段格式不正确：" + exception.getMessage());
        }
        require(file != null, "项目文件解析失败");
        require(file.sourceBoardId() != null, "项目文件缺少 sourceBoardId");
        require(file.sourceRevision() != null && file.sourceRevision() >= 0, "项目文件缺少 sourceRevision");
        require(file.exportedAt() != null, "项目文件缺少 exportedAt");
        require(file.board() != null, "项目文件缺少 board 元数据");
        require(file.graph() != null, "项目文件缺少 graph 数据");
        require(file.canvas() != null, "项目文件缺少 canvas 数据");
        require(file.assets() != null, "项目文件缺少 assets 数组");

        BoardLayoutStyle layoutStyle = parseLayoutStyle(file.board().layoutStyle());
        String title = normalizeTitle(file.board().title(), "未命名画布");
        require(title.length() <= 255, "画布标题不能超过 255 个字符");
        String radialLayoutJson = file.board().radialLayoutJson();
        require(radialLayoutJson == null || radialLayoutJson.length() <= 16 * 1024 * 1024,
                "树形图排列记忆数据过大");
        ProjectCamera camera = normalizeCamera(file.board().camera());

        List<ProjectShape> rawShapes = file.graph().shapes();
        require(rawShapes != null, "graph.shapes 必须是数组");
        require(rawShapes.size() <= MAX_GRAPH_SHAPES, "节点数量超过上限 " + MAX_GRAPH_SHAPES);
        Set<String> shapeIds = new HashSet<>();
        for (ProjectShape shape : rawShapes) {
            require(shape != null, "graph.shapes 中存在空节点");
            require(shape.id() != null && !shape.id().isBlank(), "节点缺少 id");
            require(shapeIds.add(shape.id()), "节点 id 重复：" + shape.id());
            require(shape.title() != null && shape.title().length() <= 2000, "节点标题为空或过长");
            require(shape.shape() != null && !shape.shape().isBlank() && shape.shape().length() <= 64,
                    "节点图形类型不正确");
            require(shape.level() != null && shape.level() >= 0, "节点 level 不正确");
            require(isFinite(shape.x()) && isFinite(shape.y()), "节点坐标不正确");
            require(isFinite(shape.width()) && shape.width() > 0 && isFinite(shape.height()) && shape.height() > 0,
                    "节点尺寸不正确");
            if (shape.visual() != null) {
                require(shape.visual().size() <= 64, "节点视觉属性过多");
                for (Map.Entry<String, String> entry : shape.visual().entrySet()) {
                    require(entry.getKey() != null && entry.getKey().length() <= 64
                            && entry.getValue() != null && entry.getValue().length() <= 256, "节点视觉属性不正确");
                }
            }
        }

        List<ProjectEdge> rawEdges = file.graph().edges();
        require(rawEdges != null, "graph.edges 必须是数组");
        require(rawEdges.size() <= MAX_GRAPH_EDGES, "连线数量超过上限 " + MAX_GRAPH_EDGES);
        Set<String> edgeIds = new HashSet<>();
        for (ProjectEdge edge : rawEdges) {
            require(edge != null, "graph.edges 中存在空连线");
            require(edge.id() != null && !edge.id().isBlank(), "连线缺少 id");
            require(edgeIds.add(edge.id()), "连线 id 重复：" + edge.id());
            require(edge.fromShapeId() != null && shapeIds.contains(edge.fromShapeId()), "连线起点节点不存在");
            require(edge.toShapeId() != null && shapeIds.contains(edge.toShapeId()), "连线终点节点不存在");
            int weight = edge.weight() == null ? 2 : edge.weight();
            require(weight >= 1 && weight <= 4, "连线粗细必须在 1 到 4 之间");
            int sortOrder = edge.sortOrder() == null ? 0 : edge.sortOrder();
            require(sortOrder >= 0, "连线排序值不能为负数");
            require(edge.side() == null || "LEFT".equals(edge.side()) || "RIGHT".equals(edge.side()),
                    "连线 side 只能是 LEFT 或 RIGHT");
            if (edge.label() != null) {
                require(edge.label().length() <= 255, "连线标签过长");
            }
        }

        Map<String, ProjectAsset> assetMeta = new LinkedHashMap<>();
        long maxBase64Length = ((projectMaxImageBytes + 2) / 3) * 4 + 16;
        for (ProjectAsset asset : file.assets()) {
            require(asset != null, "assets 中存在空资产");
            require(asset.id() != null && !asset.id().isBlank(), "图片资产缺少 id");
            require(!assetMeta.containsKey(asset.id()), "图片资产 id 重复：" + asset.id());
            String mime = asset.mimeType() == null ? "" : asset.mimeType().toLowerCase(Locale.ROOT);
            require("image/png".equals(mime) || "image/jpeg".equals(mime) || "image/jpg".equals(mime),
                    "图片资产只支持 PNG 或 JPEG");
            require(asset.data() != null && !asset.data().isBlank(), "图片资产数据为空");
            require(asset.data().length() <= maxBase64Length,
                    "单张图片不能超过 " + (projectMaxImageBytes / 1024 / 1024) + "MB");
            if (asset.width() != null) {
                require(asset.width() > 0 && asset.width() <= 4096, "图片宽度不正确");
            }
            if (asset.height() != null) {
                require(asset.height() > 0 && asset.height() <= 4096, "图片高度不正确");
            }
            assetMeta.put(asset.id(), asset);
        }

        List<JsonNode> records = file.canvas().records();
        require(records != null, "canvas.records 必须是数组");
        require(records.size() <= MAX_CANVAS_RECORDS, "画布记录数量超过上限 " + MAX_CANVAS_RECORDS);

        Set<String> graphTldrawIds = new HashSet<>();
        for (ProjectShape shape : rawShapes) {
            graphTldrawIds.add("shape:" + shape.id());
        }
        for (ProjectEdge edge : rawEdges) {
            graphTldrawIds.add("shape:" + edge.id());
        }

        Set<String> recordIds = new HashSet<>();
        Set<String> freeShapeIds = new LinkedHashSet<>();
        List<JsonNode> bindingRecords = new ArrayList<>();
        List<String> parentRefs = new ArrayList<>();
        Set<String> usedAssetIds = new LinkedHashSet<>();
        int imageCount = 0;
        for (JsonNode record : records) {
            require(record != null && record.isObject(), "canvas.records 中存在非对象记录");
            String typeName = record.path("typeName").asText("");
            String id = record.path("id").asText("");
            if (typeName.isBlank()) {
                typeName = record.has("type") ? "shape" : "";
            }
            require(!id.isBlank(), "画布记录缺少 id");
            require(recordIds.add(id), "画布记录 id 重复：" + id);
            if ("asset".equals(typeName)) {
                require(id.startsWith("asset:"), "资产记录 id 格式不正确：" + id);
                String assetId = id.substring("asset:".length());
                require(!assetId.isBlank() && assetMeta.containsKey(assetId), "资产记录引用了不存在的图片资产：" + id);
                continue;
            }
            if ("shape".equals(typeName)) {
                require(id.startsWith("shape:"), "图形记录 id 格式不正确：" + id);
                require(!graphTldrawIds.contains(id), "画布记录与结构化节点 id 冲突：" + id);
                freeShapeIds.add(id);
                String type = record.path("type").asText("");
                require(!type.isBlank() && type.length() <= 64, "图形记录缺少 type");
                JsonNode props = record.get("props");
                require(props != null && props.isObject(), "图形记录缺少 props：" + id);
                JsonNode xNode = record.get("x");
                JsonNode yNode = record.get("y");
                require(xNode != null && xNode.isNumber() && yNode != null && yNode.isNumber(),
                        "图形记录坐标不正确：" + id);
                String parentId = record.path("parentId").asText("");
                if (parentId.startsWith("shape:")) {
                    parentRefs.add(parentId);
                }
                if ("image".equals(type)) {
                    imageCount++;
                    String assetRef = props.path("assetId").asText("");
                    require(assetRef.startsWith("asset:"), "图片元素缺少资产引用：" + id);
                    String assetId = assetRef.substring("asset:".length());
                    require(!assetId.isBlank() && assetMeta.containsKey(assetId), "图片元素引用了不存在的图片资产：" + id);
                    usedAssetIds.add(assetId);
                }
                continue;
            }
            if ("binding".equals(typeName)) {
                require(id.startsWith("binding:"), "绑定记录 id 格式不正确：" + id);
                String type = record.path("type").asText("");
                require(!type.isBlank() && type.length() <= 64, "绑定记录缺少 type");
                String fromId = record.path("fromId").asText("");
                String toId = record.path("toId").asText("");
                require(!fromId.isBlank() && !toId.isBlank(), "绑定记录缺少端点：" + id);
                bindingRecords.add(record);
                continue;
            }
            throw new IllegalArgumentException("不支持的项目文件画布记录类型：" + typeName);
        }

        if (imageCount > projectMaxImages) {
            throw new IllegalArgumentException("项目包含 " + imageCount + " 个图片元素，超过项目 JSON 导入上限 "
                    + projectMaxImages + " 个，图片数量超限，无法导入");
        }
        for (String assetId : assetMeta.keySet()) {
            if (!usedAssetIds.contains(assetId)) {
                throw new IllegalArgumentException("项目文件包含未被画布使用的图片资产：" + assetId);
            }
        }
        for (String parentId : parentRefs) {
            if (!freeShapeIds.contains(parentId) && !graphTldrawIds.contains(parentId)) {
                throw new IllegalArgumentException("图形记录的父级引用不存在：" + parentId);
            }
        }
        for (JsonNode binding : bindingRecords) {
            String fromId = binding.path("fromId").asText();
            String toId = binding.path("toId").asText();
            if (!freeShapeIds.contains(fromId)) {
                throw new IllegalArgumentException("绑定记录的起点元素不存在：" + fromId);
            }
            if (!freeShapeIds.contains(toId) && !graphTldrawIds.contains(toId)) {
                throw new IllegalArgumentException("绑定记录的终点元素不存在：" + toId);
            }
        }

        Map<String, DecodedImage> decodedAssets = new LinkedHashMap<>();
        for (ProjectAsset asset : file.assets()) {
            decodedAssets.put(asset.id(), decodeImage(asset));
        }
        return new ValidatedProject(file, layoutStyle, title, camera, assetMeta, decodedAssets, records,
                bindingRecords, freeShapeIds);
    }

    private DecodedImage decodeImage(ProjectAsset asset) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(asset.data());
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("图片数据不是有效的 base64：" + asset.id());
        }
        if (raw.length == 0) {
            throw new IllegalArgumentException("图片数据为空：" + asset.id());
        }
        if (raw.length > projectMaxImageBytes) {
            throw new IllegalArgumentException("单张图片不能超过 " + (projectMaxImageBytes / 1024 / 1024) + "MB");
        }
        BufferedImage image;
        int width;
        int height;
        try {
            image = ImageDecoder.readBounded(raw, 4096, 4096, 20_000_000L);
            width = image.getWidth();
            height = image.getHeight();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("图片无法识别或尺寸过大：" + asset.id());
        }
        // 统一重新编码为 PNG，去掉原始文件里的元数据和潜在恶意内容
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, "png", encoded)) {
                throw new IllegalStateException("图片编码失败");
            }
        } catch (IOException exception) {
            throw new IllegalStateException("图片编码失败", exception);
        }
        byte[] png = encoded.toByteArray();
        if (png.length > projectMaxImageBytes) {
            throw new IllegalArgumentException("图片处理后仍然超过 " + (projectMaxImageBytes / 1024 / 1024) + "MB");
        }
        return new DecodedImage(asset.id(), width, height, png);
    }

    // ===== 导入落库 =====

    private ContentMaps writeContent(Board board, CurrentUser user, ValidatedProject project) {
        UUID boardId = board.getId();
        List<String> uploadedKeys = new ArrayList<>();
        List<Asset> assetEntities = new ArrayList<>();
        Map<String, UUID> assetIdMap = new LinkedHashMap<>();
        try {
            for (DecodedImage image : project.assets().values()) {
                String key = "images/%s/%s/%s.png".formatted(user.id(), boardId, UUID.randomUUID());
                StoredObject stored = objectStorageService.put(key, "image/png", image.png().length,
                        new ByteArrayInputStream(image.png()));
                uploadedKeys.add(stored.key());
                Asset entity = new Asset(user.id(), boardId, null, stored.bucket(), stored.key(), "image/png",
                        stored.size(), image.width(), image.height());
                assetEntities.add(entity);
            }
        } catch (RuntimeException exception) {
            purgeKeys(uploadedKeys);
            throw new IllegalStateException("存储导入图片失败：" + exception.getMessage(), exception);
        } catch (IOException exception) {
            purgeKeys(uploadedKeys);
            throw new IllegalStateException("存储导入图片失败：" + exception.getMessage(), exception);
        }
        registerRollbackCleanup(uploadedKeys);

        if (!assetEntities.isEmpty()) {
            assetRepository.saveAll(assetEntities);
            int index = 0;
            for (String oldId : project.assets().keySet()) {
                assetIdMap.put(oldId, assetEntities.get(index++).getId());
            }
        }

        List<ProjectShape> rawShapes = project.file().graph().shapes();
        List<Shape> shapeEntities = new ArrayList<>();
        List<String> oldShapeIds = new ArrayList<>();
        for (ProjectShape item : rawShapes) {
            Shape shape = new Shape(boardId, item.title(), item.shape(), item.level(), item.x(), item.y(),
                    item.width(), item.height());
            if (item.visual() != null) {
                try {
                    shape.applyVisual(objectMapper.writeValueAsString(item.visual()));
                } catch (JsonProcessingException exception) {
                    throw new IllegalArgumentException("节点视觉属性序列化失败", exception);
                }
            }
            shape.collapse(Boolean.TRUE.equals(item.collapsed()));
            shape.markManualSize(Boolean.TRUE.equals(item.manualSize()));
            shapeEntities.add(shape);
            oldShapeIds.add(item.id());
        }
        Map<String, UUID> shapeIdMap = new LinkedHashMap<>();
        if (!shapeEntities.isEmpty()) {
            shapeRepository.saveAll(shapeEntities);
            for (int i = 0; i < oldShapeIds.size(); i++) {
                shapeIdMap.put(oldShapeIds.get(i), shapeEntities.get(i).getId());
            }
        }

        List<ProjectEdge> rawEdges = project.file().graph().edges();
        List<BoardEdge> edgeEntities = new ArrayList<>();
        List<String> oldEdgeIds = new ArrayList<>();
        for (ProjectEdge item : rawEdges) {
            UUID fromId = shapeIdMap.get(item.fromShapeId());
            UUID toId = shapeIdMap.get(item.toShapeId());
            require(fromId != null && toId != null, "连线端点映射失败");
            BoardEdge edge = new BoardEdge(boardId, fromId, toId, item.label(), item.style(), item.color(),
                    item.weight() == null ? 2 : item.weight());
            edge.reorder(item.sortOrder() == null ? 0 : item.sortOrder(), item.side());
            edgeEntities.add(edge);
            oldEdgeIds.add(item.id());
        }
        Map<String, UUID> edgeIdMap = new LinkedHashMap<>();
        if (!edgeEntities.isEmpty()) {
            edgeRepository.saveAll(edgeEntities);
            for (int i = 0; i < oldEdgeIds.size(); i++) {
                edgeIdMap.put(oldEdgeIds.get(i), edgeEntities.get(i).getId());
            }
        }
        ContentMaps maps = new ContentMaps(shapeIdMap, edgeIdMap, assetIdMap);
        writeCanvasRecords(boardId, project, maps);
        return maps;
    }

    private void writeCanvasRecords(UUID boardId, ValidatedProject project, ContentMaps maps) {
        Map<String, String> tldrawShapeIdMap = new LinkedHashMap<>();
        for (Map.Entry<String, UUID> entry : maps.shapeIdMap().entrySet()) {
            tldrawShapeIdMap.put("shape:" + entry.getKey(), "shape:" + entry.getValue());
        }
        for (Map.Entry<String, UUID> entry : maps.edgeIdMap().entrySet()) {
            tldrawShapeIdMap.put("shape:" + entry.getKey(), "shape:" + entry.getValue());
        }
        Map<String, String> freeShapeIdMap = new LinkedHashMap<>();
        for (String oldId : project.freeShapeIds()) {
            freeShapeIdMap.put(oldId, "shape:" + UUID.randomUUID());
        }
        tldrawShapeIdMap.putAll(freeShapeIdMap);

        List<BoardCanvasElement> elements = new ArrayList<>();
        List<BoardCanvasBinding> bindings = new ArrayList<>();
        for (JsonNode record : project.records()) {
            String typeName = record.path("typeName").asText("");
            if (typeName.isBlank()) {
                typeName = "shape";
            }
            if (!"shape".equals(typeName)) {
                continue;
            }
            String oldId = record.path("id").asText();
            String newId = freeShapeIdMap.get(oldId);
            ObjectNode copy = (ObjectNode) record.deepCopy();
            copy.put("typeName", "shape");
            copy.put("id", newId);
            String parentId = copy.path("parentId").asText("");
            if (parentId.startsWith("shape:")) {
                String mappedParent = tldrawShapeIdMap.get(parentId);
                if (mappedParent != null) {
                    copy.put("parentId", mappedParent);
                }
            }
            String type = copy.path("type").asText();
            UUID newAssetId = null;
            if ("image".equals(type)) {
                ObjectNode props = ensureObject(copy, "props");
                String oldAssetRef = props.path("assetId").asText();
                String oldAssetId = oldAssetRef.substring("asset:".length());
                newAssetId = maps.assetIdMap().get(oldAssetId);
                require(newAssetId != null, "图片资产映射失败：" + oldAssetId);
                props.put("assetId", "asset:" + newAssetId);
                props.put("url", "asset://" + newAssetId);
            }
            String recordJson;
            try {
                recordJson = objectMapper.writeValueAsString(copy);
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("画布记录序列化失败：" + oldId, exception);
            }
            require(recordJson.length() <= MAX_TLDRAW_RECORD_LENGTH, "单条画布记录过大：" + oldId);
            Double x = copy.get("x") != null && copy.get("x").isNumber() ? copy.get("x").asDouble() : null;
            Double y = copy.get("y") != null && copy.get("y").isNumber() ? copy.get("y").asDouble() : null;
            JsonNode props = copy.get("props");
            Double width = props != null && props.path("w").isNumber() ? props.path("w").asDouble() : null;
            Double height = props != null && props.path("h").isNumber() ? props.path("h").asDouble() : null;
            elements.add(new BoardCanvasElement(boardId, newId, type, recordJson, x, y, width, height, newAssetId));
        }
        for (JsonNode record : project.bindingRecords()) {
            String oldFrom = record.path("fromId").asText();
            String oldTo = record.path("toId").asText();
            String newFrom = tldrawShapeIdMap.get(oldFrom);
            String newTo = tldrawShapeIdMap.get(oldTo);
            require(newFrom != null, "绑定的起点元素映射失败：" + oldFrom);
            require(newTo != null, "绑定的终点元素映射失败：" + oldTo);
            ObjectNode copy = (ObjectNode) record.deepCopy();
            String newId = "binding:" + UUID.randomUUID();
            copy.put("typeName", "binding");
            copy.put("id", newId);
            copy.put("fromId", newFrom);
            copy.put("toId", newTo);
            String recordJson;
            try {
                recordJson = objectMapper.writeValueAsString(copy);
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("绑定记录序列化失败", exception);
            }
            require(recordJson.length() <= MAX_TLDRAW_RECORD_LENGTH, "单条画布绑定过大");
            bindings.add(new BoardCanvasBinding(boardId, newId, copy.path("type").asText(), recordJson));
        }
        if (!elements.isEmpty()) {
            elementRepository.saveAll(elements);
        }
        if (!bindings.isEmpty()) {
            bindingRepository.saveAll(bindings);
        }
    }

    private void applyBoardMeta(Board board, ValidatedProject project, ContentMaps maps) {
        board.changeLayoutStyle(project.layoutStyle());
        board.rememberRadialLayout(remapRadialLayout(project.file().board().radialLayoutJson(), project, maps));
    }

    /** 树形图排列记忆里保存了旧节点/连线 id，导入后替换成新 id 并重算结构签名 */
    private String remapRadialLayout(String oldJson, ValidatedProject project, ContentMaps maps) {
        if (oldJson == null || oldJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(oldJson);
            JsonNode nodes = root.get("nodes");
            if (nodes == null || !nodes.isArray()) {
                return null;
            }
            List<String> nodeIds = new ArrayList<>();
            ArrayNode remappedNodes = objectMapper.createArrayNode();
            for (JsonNode node : nodes) {
                String oldId = node.path("id").asText("");
                UUID newId = maps.shapeIdMap().get(oldId);
                if (newId == null) {
                    return null;
                }
                ObjectNode copy = (ObjectNode) node.deepCopy();
                copy.put("id", newId.toString());
                remappedNodes.add(copy);
                nodeIds.add(newId.toString());
            }
            Collections.sort(nodeIds);
            List<String> edgeKeys = new ArrayList<>();
            for (ProjectEdge edge : project.file().graph().edges()) {
                UUID from = maps.shapeIdMap().get(edge.fromShapeId());
                UUID to = maps.shapeIdMap().get(edge.toShapeId());
                if (from != null && to != null) {
                    edgeKeys.add(from + "#" + to);
                }
            }
            Collections.sort(edgeKeys);
            ObjectNode result = objectMapper.createObjectNode();
            result.put("signature", String.join(",", nodeIds) + "|" + String.join(",", edgeKeys));
            result.set("nodes", remappedNodes);
            return objectMapper.writeValueAsString(result);
        } catch (Exception exception) {
            log.warn("导入时重映射树形图排列记忆失败，已忽略：{}", exception.getMessage());
            return null;
        }
    }

    // ===== 通用辅助 =====

    private String uniqueTitle(UUID ownerId, String baseTitle) {
        String base = baseTitle.length() > 200 ? baseTitle.substring(0, 200) : baseTitle;
        if (!boardRepository.existsByOwnerIdAndTitle(ownerId, base)) {
            return base;
        }
        String candidate = base + "（导入）";
        int index = 2;
        while (boardRepository.existsByOwnerIdAndTitle(ownerId, candidate)) {
            candidate = base + "（导入" + index++ + "）";
        }
        return candidate;
    }

    private String normalizeTitle(String title, String fallback) {
        if (title == null || title.isBlank()) {
            return fallback;
        }
        return title.trim();
    }

    private BoardLayoutStyle parseLayoutStyle(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("项目文件缺少布局风格");
        }
        try {
            return BoardLayoutStyle.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("项目文件布局风格不正确：" + value);
        }
    }

    private UUID parseUuid(String value, String message) {
        try {
            return UUID.fromString(value);
        } catch (Exception exception) {
            throw new IllegalArgumentException(message);
        }
    }

    private boolean isFinite(Double value) {
        return value != null && Double.isFinite(value);
    }

    private void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private void registerRollbackCleanup(List<String> uploadedKeys) {
        if (uploadedKeys.isEmpty() || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        List<String> keys = List.copyOf(uploadedKeys);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    purgeKeys(keys);
                }
            }
        });
    }

    private void registerAfterCommit(Runnable runnable) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            runnable.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                runnable.run();
            }
        });
    }

    private void purgeKeys(List<String> keys) {
        for (String key : keys) {
            try {
                objectStorageService.delete(key);
            } catch (Exception exception) {
                log.warn("清理图片对象失败：key={} error={}", key, exception.getMessage());
            }
        }
    }

    private record ValidatedProject(
            ProjectFile file,
            BoardLayoutStyle layoutStyle,
            String title,
            ProjectCamera camera,
            Map<String, ProjectAsset> assetMeta,
            Map<String, DecodedImage> assets,
            List<JsonNode> records,
            List<JsonNode> bindingRecords,
            Set<String> freeShapeIds) {
    }

    private record DecodedImage(String id, int width, int height, byte[] png) {
    }

    private record ContentMaps(Map<String, UUID> shapeIdMap, Map<String, UUID> edgeIdMap, Map<String, UUID> assetIdMap) {
    }
}
