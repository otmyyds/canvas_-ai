package com.picturecreate.doccanvas.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.AdoptEdge;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.AdoptNode;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.AdoptionResult;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.ChildOrder;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.CollapseResult;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.DeleteResult;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.ReorderResult;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier.TitleUpdateResult;

/**
 * 用户手动编辑画布结构：新建子节点、删除节点（思维导图连带子树）。
 * 图算法与重排复用 BoardActionApplier，这里只做画布归属校验。
 */
@Service
public class ShapeEditService {

    private static final Logger log = LoggerFactory.getLogger(ShapeEditService.class);

    private final BoardService boardService;
    private final BoardActionApplier actionApplier;
    private final ShapeRepository shapeRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final ObjectMapper objectMapper;

    public ShapeEditService(BoardService boardService, BoardActionApplier actionApplier,
            ShapeRepository shapeRepository,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository,
            ObjectMapper objectMapper) {
        this.boardService = boardService;
        this.actionApplier = actionApplier;
        this.shapeRepository = shapeRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.objectMapper = objectMapper;
    }

    /** 新建节点：parentId 为空时创建独立根节点，否则在父节点下新建子节点并重排所属分量 */
    @Transactional
    public BoardActionApplier.CreateNodeResult createNode(UUID boardId, CurrentUser user, Long expectedRevision,
            UUID parentId, String title) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        return actionApplier.createNode(boardId, parentId, title);
    }

    /** 删除节点：思维导图删除整棵子树，其他分量只删节点本身，连带清理连线 */
    @Transactional
    public DeleteResult delete(UUID boardId, CurrentUser user, Long expectedRevision, UUID shapeId) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        return actionApplier.deleteForUser(boardId, shapeId);
    }

    /** 修改节点标题：按新文字重算尺寸并只重排所属分量，不重排整张画布 */
    @Transactional
    public TitleUpdateResult updateTitle(UUID boardId, CurrentUser user, Long expectedRevision, UUID shapeId,
            String title, String visualJson, double width, double height) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        return actionApplier.updateTitleForUser(boardId, shapeId, title, visualJson, width, height);
    }

    /** 字段编辑结果：保存后的节点 + 需要同步的变更节点（逻辑图改尺寸会重排分量）+ 最新 revision */
    public record FieldUpdateResult(Shape shape, List<Shape> changedShapes, long revision) {
    }

    /** 普通字段编辑：拖动、改色、改尺寸，普通节点不触发布局；逻辑图 fork 节点改尺寸后重排分量保持连线间距 */
    @Transactional
    public FieldUpdateResult updateFields(UUID boardId, CurrentUser user, Long expectedRevision, UUID shapeId,
            String title, double x, double y, double width, double height, String visualJson) {
        Board board = boardService.lockForEdit(boardId, user, expectedRevision);
        // 先锁 boards 行再写 shapes，保证与布局/AI 落库的加锁顺序一致，避免 AB-BA 死锁
        Shape shape = shapeRepository.findById(shapeId)
                .filter(found -> found.getBoardId().equals(boardId))
                .orElseThrow(() -> new NotFoundException("图形节点不存在"));
        double oldWidth = shape.getWidth();
        double oldHeight = shape.getHeight();
        shape.applyUserEdit(title, x, y, width, height);
        boolean sizeChanged = Math.abs(oldWidth - width) > 0.01 || Math.abs(oldHeight - height) > 0.01;
        List<Shape> changedShapes = List.of();
        if (sizeChanged) {
            shape.markManualSize(true);
            changedShapes = actionApplier.applyManualForkResize(boardId, shape);
        }
        if (visualJson != null) {
            shape.applyVisual(visualJson);
        }
        Shape saved = shapeRepository.save(shape);
        long revision = boardService.bumpRevision(board);
        List<Shape> responseShapes = new ArrayList<>(changedShapes);
        if (responseShapes.stream().noneMatch(item -> item.getId().equals(saved.getId()))) {
            responseShapes.add(saved);
        }
        return new FieldUpdateResult(saved, responseShapes, revision);
    }

    /** 调整同级顺序（逻辑图一级分支同时提交左右侧），重排该分量 */
    @Transactional
    public ReorderResult reorderChildren(UUID boardId, CurrentUser user, Long expectedRevision, UUID parentId,
            List<ChildOrder> children) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        return actionApplier.reorderChildren(boardId, parentId, children);
    }

    /** 折叠/展开节点：折叠后后代节点不参与布局与渲染 */
    @Transactional
    public CollapseResult setCollapsed(UUID boardId, CurrentUser user, Long expectedRevision, UUID shapeId,
            boolean collapsed) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        return actionApplier.setCollapsed(boardId, shapeId, collapsed);
    }

    /** 纳管画布上手绘的自由图形与连线，保持原坐标尺寸，不触发布局 */
    @Transactional
    public AdoptionResult adopt(UUID boardId, CurrentUser user, Long expectedRevision, List<AdoptNode> nodes,
            List<AdoptEdge> edges) {
        boardService.lockForEdit(boardId, user, expectedRevision);
        AdoptionResult result = actionApplier.adopt(boardId, nodes, edges);
        cleanupAdoptedCanvasRecords(boardId, nodes, edges);
        return result;
    }

    /** 纳管成功后删除这些自由元素及其绑定，避免刷新后自由图形与结构节点重复出现 */
    private void cleanupAdoptedCanvasRecords(UUID boardId, List<AdoptNode> nodes, List<AdoptEdge> edges) {
        Set<String> localIds = new LinkedHashSet<>();
        if (nodes != null) {
            for (AdoptNode node : nodes) {
                if (node != null && node.localId() != null && !node.localId().isBlank()) {
                    localIds.add(node.localId());
                }
            }
        }
        if (edges != null) {
            for (AdoptEdge edge : edges) {
                if (edge != null && edge.localId() != null && !edge.localId().isBlank()) {
                    localIds.add(edge.localId());
                }
            }
        }
        if (localIds.isEmpty()) {
            return;
        }
        int removedElements = elementRepository.deleteByBoardIdAndElementIdIn(boardId, localIds);
        List<String> bindingIds = new ArrayList<>();
        for (BoardCanvasBinding binding : bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId)) {
            try {
                JsonNode record = objectMapper.readTree(binding.getRecordJson());
                String fromId = record == null ? null : record.path("fromId").asText(null);
                if (fromId != null && localIds.contains(fromId)) {
                    bindingIds.add(binding.getBindingId());
                }
            } catch (Exception exception) {
                log.warn("解析自由绑定失败：boardId={} bindingId={}", boardId, binding.getBindingId());
            }
        }
        if (!bindingIds.isEmpty()) {
            bindingRepository.deleteByBoardIdAndBindingIdIn(boardId, bindingIds);
        }
        log.info("纳管后清理自由元素：boardId={} elements={} bindings={}", boardId, removedElements, bindingIds.size());
    }
}
