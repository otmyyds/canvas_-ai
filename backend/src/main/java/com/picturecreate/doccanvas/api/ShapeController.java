package com.picturecreate.doccanvas.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse;
import com.picturecreate.doccanvas.api.dto.BoardMutationDtos.BoardMutationResponse;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.service.ShapeEditService.FieldUpdateResult;
import com.picturecreate.doccanvas.service.BoardService;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;
import com.picturecreate.doccanvas.service.NotFoundException;
import com.picturecreate.doccanvas.service.ShapeEditService;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier;

import jakarta.servlet.http.HttpServletRequest;

/** 图形节点（思维导图/流程图节点）读取与编辑接口 */
@RestController
public class ShapeController {

    private static final Logger log = LoggerFactory.getLogger(ShapeController.class);
    private final ShapeRepository shapeRepository;
    private final BoardService boardService;
    private final ShapeEditService shapeEditService;
    private final CurrentUserService currentUserService;
    private final ObjectMapper objectMapper;

    public ShapeController(ShapeRepository shapeRepository, BoardService boardService,
            ShapeEditService shapeEditService, CurrentUserService currentUserService, ObjectMapper objectMapper) {
        this.shapeRepository = shapeRepository;
        this.boardService = boardService;
        this.shapeEditService = shapeEditService;
        this.currentUserService = currentUserService;
        this.objectMapper = objectMapper;
    }

    /** 新建节点（body: { parentId, title }）：parentId 为空时创建独立根节点，否则挂到父节点下并重排分量 */
    @PostMapping("/api/boards/{boardId}/shapes")
    public Result<ShapeCreateResponse> create(@PathVariable UUID boardId, @RequestBody ShapeCreateRequest body,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("新建图形节点：boardId={} parentId={} title={}", boardId, body.parentId(), body.title());
        BoardActionApplier.CreateNodeResult result = shapeEditService.createNode(boardId, user,
                body.expectedRevision(), body.parentId(), body.title());
        return Result.success(ShapeCreateResponse.from(result));
    }

    @GetMapping("/api/boards/{boardId}/shapes")
    public Result<List<ShapeResponse>> list(@PathVariable UUID boardId, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        // 必须先校验画布归属：这里直接按 boardId 查表，不校验就等于任何登录用户
        // 传别人的 boardId 就能读到别人画布的全部节点（同类的 update/delete 都有这一步）
        boardService.getOwned(boardId, user);
        log.info("查询图形节点列表：boardId={}", boardId);
        return Result.success(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId).stream()
                .map(ShapeResponse::from)
                .toList());
    }

    /** 回写用户手动编辑（拖动位置 / 改标题 / 改尺寸），返回 revision 与变更节点增量 */
    @PatchMapping("/api/shapes/{shapeId}")
    public Result<BoardMutationResponse> update(@PathVariable UUID shapeId, @RequestBody ShapeUpdateRequest body,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        Shape shape = shapeRepository.findById(shapeId)
                .orElseThrow(() -> new NotFoundException("图形节点不存在"));
        boardService.getOwned(shape.getBoardId(), user);
        String visualJson = body.visual() == null ? null : writeVisual(body.visual());
        // 标题变化会影响节点尺寸和兄弟位置，交给布局服务按新文字重排所属分量；
        // 拖动、改色、改尺寸等普通编辑仍然只写字段，不触发布局。
        if (body.title() != null && !body.title().equals(shape.getTitle())) {
            // 标题请求可以只带 title：缺省尺寸沿用当前值，避免 primitive 默认 0 把手动节点夹成最小尺寸
            double width = body.width() != null ? body.width() : shape.getWidth();
            double height = body.height() != null ? body.height() : shape.getHeight();
            var result = shapeEditService.updateTitle(shape.getBoardId(), user, body.expectedRevision(), shapeId,
                    body.title(), visualJson, width, height);
            Shape saved = result.shape();
            log.info("修改图形节点标题：shapeId={} title={} pos=({},{}) size={}x{}", shapeId, saved.getTitle(),
                    saved.getX(), saved.getY(), saved.getWidth(), saved.getHeight());
            return Result.success(new BoardMutationResponse(result.revision(),
                    result.changedShapes().stream().map(ShapeResponse::from).toList(),
                    List.of(), List.of(), List.of()));
        }
        if (body.width() == null || body.height() == null) {
            throw new IllegalArgumentException("缺少节点尺寸");
        }
        FieldUpdateResult result = shapeEditService.updateFields(shape.getBoardId(), user,
                body.expectedRevision(), shapeId, body.title(), body.x(), body.y(), body.width(), body.height(),
                visualJson);
        Shape saved = result.shape();
        log.info("更新图形节点：shapeId={} title={} pos=({},{}) size={}x{}", shapeId, saved.getTitle(),
                saved.getX(), saved.getY(), saved.getWidth(), saved.getHeight());
        return Result.success(new BoardMutationResponse(result.revision(),
                result.changedShapes().stream().map(ShapeResponse::from).toList(),
                List.of(), List.of(), List.of()));
    }

    /**
     * 删除图形节点。
     *
     * 无返回体必须显式声明 204：Spring 对无返回值且无 @ResponseStatus 的处理器默认回 200 + 空 body，
     * 前端 request() 只在 204 时跳过解析，200 会拿空 body 去调 response.json() 抛 SyntaxError。
     */
    @DeleteMapping("/api/shapes/{shapeId}")
    public Result<BoardMutationResponse> delete(@PathVariable UUID shapeId,
            @RequestParam(required = false) Long expectedRevision, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("删除图形节点：shapeId={} expectedRevision={}", shapeId, expectedRevision);
        Shape shape = shapeRepository.findById(shapeId)
                .orElseThrow(() -> new NotFoundException("图形节点不存在"));
        // 思维导图分量删整棵子树并清理连线，剩余节点原地重排
        var result = shapeEditService.delete(shape.getBoardId(), user, expectedRevision, shapeId);
        return Result.success(new BoardMutationResponse(result.revision(),
                result.changedShapes().stream().map(ShapeResponse::from).toList(),
                List.of(), result.removedShapeIds(), result.removedEdgeIds()));
    }

    /** 新建节点的增量响应：前端据此合并节点/连线，不重新拉取整张画布 */
    public record ShapeCreateResponse(ShapeResponse created, List<ShapeResponse> changedShapes,
            List<BoardEdgeResponse> changedEdges, long revision, List<UUID> removedShapeIds,
            List<UUID> removedEdgeIds) {

        public static ShapeCreateResponse from(BoardActionApplier.CreateNodeResult result) {
            return new ShapeCreateResponse(
                    ShapeResponse.from(result.created()),
                    result.changedShapes().stream().map(ShapeResponse::from).toList(),
                    result.changedEdges().stream().map(BoardEdgeResponse::from).toList(),
                    result.revision(), result.removedShapeIds(), result.removedEdgeIds());
        }
    }

    public record ShapeResponse(
            UUID id,
            UUID boardId,
            String title,
            String shape,
            int level,
            double x,
            double y,
            double width,
            double height,
            Map<String, String> visual,
            boolean collapsed,
            Instant createdAt,
            boolean manualSize) {

        /** 仅用于解析库里存的视觉属性 JSON，字段都是字符串，不需要全局序列化配置 */
        private static final ObjectMapper VISUAL_MAPPER = new ObjectMapper();

        public static ShapeResponse from(Shape shape) {
            return new ShapeResponse(shape.getId(), shape.getBoardId(), shape.getTitle(), shape.getShape(),
                    shape.getLevel(), shape.getX(), shape.getY(), shape.getWidth(), shape.getHeight(),
                    readVisual(shape.getVisualJson()), shape.isCollapsed(), shape.getCreatedAt(),
                    shape.isManualSize());
        }

        private static Map<String, String> readVisual(String visualJson) {
            if (visualJson == null || visualJson.isBlank()) {
                return null;
            }
            try {
                return VISUAL_MAPPER.readValue(visualJson, new TypeReference<Map<String, String>>() {
                });
            } catch (JsonProcessingException exception) {
                return null;
            }
        }
    }

    /** 用户编辑图形节点的请求体（标题/位置/尺寸/视觉属性 + 期望内容版本）；尺寸可缺省表示沿用当前值 */
    public record ShapeUpdateRequest(String title, double x, double y, Double width, Double height,
            Map<String, String> visual, Long expectedRevision) {
    }

    /** 新建节点的请求体：父节点 id（可为空，表示创建根节点）+ 可选标题 + 期望内容版本 */
    public record ShapeCreateRequest(UUID parentId, String title, Long expectedRevision) {
    }

    /** 视觉属性序列化：写入前转成库里的 JSON 文本 */
    private String writeVisual(Map<String, String> visual) {
        try {
            return objectMapper.writeValueAsString(visual);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("视觉属性格式不正确", exception);
        }
    }
}
