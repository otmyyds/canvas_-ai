package com.picturecreate.doccanvas.api;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.picturecreate.doccanvas.api.dto.BoardMutationDtos.BoardMutationResponse;
import com.picturecreate.doccanvas.api.dto.StructurePatchDtos.StructurePatchRequest;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.BoardStructurePatchService;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 手工结构编辑的撤销/重做接口。
 * 接收前端计算出的前后差异补丁，按原始 id 原子写回节点与连线。
 */
@RestController
public class StructurePatchController {

    private final BoardStructurePatchService patchService;
    private final CurrentUserService currentUserService;

    public StructurePatchController(BoardStructurePatchService patchService,
            CurrentUserService currentUserService) {
        this.patchService = patchService;
        this.currentUserService = currentUserService;
    }

    @PostMapping("/api/boards/{boardId}/structure/patch")
    public Result<BoardMutationResponse> applyPatch(@PathVariable UUID boardId,
            @RequestBody StructurePatchRequest body, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        return Result.success(patchService.apply(boardId, user, body));
    }
}
