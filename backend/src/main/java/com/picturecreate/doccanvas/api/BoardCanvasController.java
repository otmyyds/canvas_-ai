package com.picturecreate.doccanvas.api;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasSaveRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasRevisionResponse;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.BoardCanvasService;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 画布规范化读取与自由元素保存接口。 */
@RestController
@RequestMapping("/api/boards/{boardId}/canvas")
public class BoardCanvasController {

    private static final Logger log = LoggerFactory.getLogger(BoardCanvasController.class);

    private final BoardCanvasService canvasService;
    private final CurrentUserService currentUserService;

    public BoardCanvasController(BoardCanvasService canvasService, CurrentUserService currentUserService) {
        this.canvasService = canvasService;
        this.currentUserService = currentUserService;
    }

    @GetMapping
    public Result<BoardCanvasResponse> load(@PathVariable UUID boardId,
            @RequestParam(required = false) Double minX, @RequestParam(required = false) Double minY,
            @RequestParam(required = false) Double maxX, @RequestParam(required = false) Double maxY,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("查询画布内容：boardId={} viewport=({},{},{},{})", boardId, minX, minY, maxX, maxY);
        return Result.success(canvasService.load(boardId, user, minX, minY, maxX, maxY));
    }

    @PutMapping
    public Result<CanvasRevisionResponse> save(@PathVariable UUID boardId, @RequestBody BoardCanvasSaveRequest body,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        return Result.success(canvasService.save(boardId, user, body));
    }
}
