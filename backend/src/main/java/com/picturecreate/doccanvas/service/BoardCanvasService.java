package com.picturecreate.doccanvas.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasSaveRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasBindingRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasBindingResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementVersion;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasRevisionResponse;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;

/**
 * 画布规范化读取与自由元素保存。
 *
 * 结构化节点/连线留在 shapes/board_edges；自由 tldraw shape 和 binding 存单独表。
 * 编辑器不再读写完整 tldraw 快照；项目导出、分享和 AI 回退均从这里的权威元素生成。
 * 保存使用 expectedRevision + 逐元素 version 做乐观并发控制，并按 id 差量写入。
 */
@Service
public class BoardCanvasService {

    private static final Logger log = LoggerFactory.getLogger(BoardCanvasService.class);
    private static final int MAX_RECORD_JSON_LENGTH = 4 * 1024 * 1024;
    private static final int MAX_ELEMENTS = 5000;
    private static final int MAX_BINDINGS = 10000;
    private static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024;

    private final BoardService boardService;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final AssetRepository assetRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final BoardEditingGuard editingGuard;
    private final ObjectMapper objectMapper;

    public BoardCanvasService(BoardService boardService,
            ShapeRepository shapeRepository, BoardEdgeRepository edgeRepository, AssetRepository assetRepository,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository,
            BoardEditingGuard editingGuard, ObjectMapper objectMapper) {
        this.boardService = boardService;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.assetRepository = assetRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.editingGuard = editingGuard;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public BoardCanvasResponse load(UUID boardId, CurrentUser user) {
        return load(boardId, user, null, null, null, null);
    }

    /** 带视口查询的读取：传了 bounds 时自由元素按坐标范围过滤，绑定只返回起点在结果内的记录 */
    @Transactional(readOnly = true)
    public BoardCanvasResponse load(UUID boardId, CurrentUser user, Double minX, Double minY, Double maxX,
            Double maxY) {
        Board board = boardService.getOwned(boardId, user);
        boolean hasViewport = minX != null || minY != null || maxX != null || maxY != null;
        boolean validViewport = minX != null && minY != null && maxX != null && maxY != null
                && Double.isFinite(minX) && Double.isFinite(minY) && Double.isFinite(maxX) && Double.isFinite(maxY)
                && minX <= maxX && minY <= maxY;
        if (hasViewport && !validViewport) {
            throw new IllegalArgumentException("视口范围不正确");
        }
        List<com.picturecreate.doccanvas.api.ShapeController.ShapeResponse> shapes = shapeRepository
                .findByBoardIdOrderByCreatedAtAsc(boardId).stream()
                .map(com.picturecreate.doccanvas.api.ShapeController.ShapeResponse::from)
                .toList();
        List<com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse> edges = edgeRepository
                .findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId).stream()
                .map(com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse::from)
                .toList();
        List<BoardCanvasElement> elementRows = validViewport
                ? elementRepository.findByBoardIdInViewport(boardId, minX, minY, maxX, maxY)
                : elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        List<CanvasElementResponse> elements = elementRows.stream()
                .map(element -> new CanvasElementResponse(element.getElementId(), element.getElementType(),
                        element.getRecordJson(), element.getX(), element.getY(), element.getWidth(),
                        element.getHeight(), element.getAssetId(), element.getVersion()))
                .toList();
        Set<String> elementIds = elements.stream().map(CanvasElementResponse::elementId)
                .collect(Collectors.toSet());
        List<CanvasBindingResponse> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId).stream()
                .filter(binding -> !validViewport || bindingFromIdIncluded(binding, elementIds))
                .map(binding -> new CanvasBindingResponse(binding.getBindingId(), binding.getBindingType(),
                        binding.getRecordJson()))
                .toList();
        return new BoardCanvasResponse(board.getRevision(), shapes, edges, elements, bindings);
    }

    /**
     * 差量保存画布的自由元素和绑定。
     * 结构化节点/连线不走这个接口；调用方负责在保存前把结构化编辑写入 shapes/edges。
     * expectedRevision 不一致、元素已被其他保存修改/删除时返回 409（IllegalStateException）。
     */
    @Transactional
    public CanvasRevisionResponse save(UUID boardId, CurrentUser user, BoardCanvasSaveRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("保存请求不能为空");
        }
        Board board = boardService.lockOwned(boardId, user.id());
        editingGuard.assertEditable(boardId);
        boardService.assertRevision(board, request.expectedRevision());

        List<CanvasElementRequest> requestedElements = request.elements() == null ? List.of() : request.elements();
        List<CanvasBindingRequest> requestedBindings = request.bindings() == null ? List.of() : request.bindings();
        if (requestedElements.size() > MAX_ELEMENTS) {
            throw new IllegalArgumentException("自由元素数量超过上限 " + MAX_ELEMENTS);
        }
        if (requestedBindings.size() > MAX_BINDINGS) {
            throw new IllegalArgumentException("自由绑定数量超过上限 " + MAX_BINDINGS);
        }

        Set<String> structuredIds = shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId).stream()
                .map(shape -> "shape:" + shape.getId())
                .collect(Collectors.toSet());
        long totalBytes = 0;
        Map<String, CanvasElementRequest> incomingElements = new LinkedHashMap<>();
        for (CanvasElementRequest item : requestedElements) {
            if (item == null) {
                continue;
            }
            validateElement(item, boardId, user);
            if (structuredIds.contains(item.elementId())) {
                throw new IllegalArgumentException("自由元素 id 与结构化节点冲突：" + item.elementId());
            }
            if (incomingElements.putIfAbsent(item.elementId(), item) != null) {
                throw new IllegalArgumentException("重复的自由元素 id：" + item.elementId());
            }
            totalBytes += item.recordJson().getBytes(StandardCharsets.UTF_8).length;
        }
        Map<String, CanvasBindingRequest> incomingBindings = new LinkedHashMap<>();
        for (CanvasBindingRequest item : requestedBindings) {
            if (item == null) {
                continue;
            }
            if (item.bindingId() == null || item.bindingId().isBlank()
                    || item.bindingType() == null || item.bindingType().isBlank()) {
                throw new IllegalArgumentException("binding 缺少 id 或 type");
            }
            validateJson(item.recordJson());
            if (incomingBindings.putIfAbsent(item.bindingId(), item) != null) {
                throw new IllegalArgumentException("重复的自由绑定 id：" + item.bindingId());
            }
            totalBytes += item.recordJson().getBytes(StandardCharsets.UTF_8).length;
        }
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("画布自由元素总大小超过上限 " + (MAX_TOTAL_BYTES / 1024 / 1024) + "MB");
        }

        boolean changed = false;
        List<CanvasElementVersion> versions = new ArrayList<>();
        List<BoardCanvasElement> existingRows = elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        Map<String, BoardCanvasElement> existingById = existingRows.stream()
                .collect(Collectors.toMap(BoardCanvasElement::getElementId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        List<BoardCanvasElement> toInsert = new ArrayList<>();
        for (CanvasElementRequest item : incomingElements.values()) {
            BoardCanvasElement existing = existingById.remove(item.elementId());
            if (existing == null) {
                if (item.version() != null && item.version() > 0) {
                    throw new IllegalStateException("自由元素已被删除，请刷新后重试：" + item.elementId());
                }
                BoardCanvasElement created = new BoardCanvasElement(boardId, item.elementId(), item.elementType(),
                        item.recordJson(), item.x(), item.y(), item.width(), item.height(), item.assetId());
                toInsert.add(created);
                versions.add(new CanvasElementVersion(item.elementId(), created.getVersion()));
                changed = true;
                continue;
            }
            if (item.version() == null) {
                throw new IllegalArgumentException("缺少自由元素版本号：" + item.elementId());
            }
            if (item.version() != existing.getVersion()) {
                throw new IllegalStateException("自由元素已被其他保存修改，请刷新后重试：" + item.elementId());
            }
            if (!sameElement(existing, item)) {
                existing.touch(item.recordJson(), item.elementType(), item.x(), item.y(), item.width(),
                        item.height(), item.assetId());
                changed = true;
            }
            versions.add(new CanvasElementVersion(existing.getElementId(), existing.getVersion()));
        }
        if (!existingById.isEmpty()) {
            elementRepository.deleteAll(existingById.values());
            changed = true;
        }
        if (!toInsert.isEmpty()) {
            elementRepository.saveAll(toInsert);
        }

        List<BoardCanvasBinding> existingBindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        Map<String, BoardCanvasBinding> existingBindingsById = existingBindings.stream()
                .collect(Collectors.toMap(BoardCanvasBinding::getBindingId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        List<BoardCanvasBinding> bindingsToInsert = new ArrayList<>();
        for (CanvasBindingRequest item : incomingBindings.values()) {
            BoardCanvasBinding existing = existingBindingsById.remove(item.bindingId());
            if (existing == null) {
                bindingsToInsert.add(new BoardCanvasBinding(boardId, item.bindingId(), item.bindingType(),
                        item.recordJson()));
                changed = true;
                continue;
            }
            if (!Objects.equals(existing.getBindingType(), item.bindingType())
                    || !Objects.equals(existing.getRecordJson(), item.recordJson())) {
                existing.touch(item.bindingType(), item.recordJson());
                changed = true;
            }
        }
        if (!existingBindingsById.isEmpty()) {
            bindingRepository.deleteAll(existingBindingsById.values());
            changed = true;
        }
        if (!bindingsToInsert.isEmpty()) {
            bindingRepository.saveAll(bindingsToInsert);
        }

        long revision = board.getRevision();
        if (changed) {
            revision = boardService.bumpRevision(board);
        }
        log.info("画布自由元素已保存：boardId={} elements={} elementsInserted={} elementsDeleted={} bindings={} changed={} revision={}",
                boardId, incomingElements.size(), toInsert.size(), existingRows.size() - (incomingElements.size() - toInsert.size()),
                incomingBindings.size(), changed, revision);
        return new CanvasRevisionResponse(revision, versions);
    }

    private boolean sameElement(BoardCanvasElement existing, CanvasElementRequest item) {
        return Objects.equals(existing.getElementType(), item.elementType())
                && Objects.equals(existing.getRecordJson(), item.recordJson())
                && Objects.equals(existing.getX(), item.x())
                && Objects.equals(existing.getY(), item.y())
                && Objects.equals(existing.getWidth(), item.width())
                && Objects.equals(existing.getHeight(), item.height())
                && Objects.equals(existing.getAssetId(), item.assetId());
    }

    private boolean bindingFromIdIncluded(BoardCanvasBinding binding, Set<String> elementIds) {
        try {
            JsonNode record = objectMapper.readTree(binding.getRecordJson());
            String fromId = record == null ? null : record.path("fromId").asText(null);
            return fromId == null || elementIds.contains(fromId);
        } catch (Exception exception) {
            return false;
        }
    }

    private void validateElement(CanvasElementRequest request, UUID boardId, CurrentUser user) {
        if (request.elementId() == null || request.elementId().isBlank()
                || request.elementType() == null || request.elementType().isBlank()) {
            throw new IllegalArgumentException("自由元素缺少 id 或 type");
        }
        validateJson(request.recordJson());
        if (request.assetId() != null) {
            Asset asset = assetRepository.findByIdAndOwnerId(request.assetId(), user.id())
                    .orElseThrow(() -> new IllegalArgumentException("图片资产不存在或无权访问"));
            if (!asset.getBoardId().equals(boardId)) {
                throw new IllegalArgumentException("图片资产不属于当前画布");
            }
        }
    }

    private void validateJson(String recordJson) {
        if (recordJson == null || recordJson.isBlank()) {
            throw new IllegalArgumentException("记录内容不能为空");
        }
        if (recordJson.length() > MAX_RECORD_JSON_LENGTH) {
            throw new IllegalArgumentException("单条画布记录过大");
        }
        try {
            JsonNode node = objectMapper.readTree(recordJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("画布记录必须是 JSON 对象");
            }
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("画布记录 JSON 格式错误", exception);
        }
    }
}
