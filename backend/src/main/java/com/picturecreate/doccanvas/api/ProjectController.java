package com.picturecreate.doccanvas.api;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectExportRequest;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectFile;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectImportResponse;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.BoardProjectService;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;

import jakarta.servlet.http.HttpServletRequest;

/** 项目文件 .doccanvas.json 导出与导入接口。 */
@RestController
@RequestMapping("/api")
public class ProjectController {

    private static final Logger log = LoggerFactory.getLogger(ProjectController.class);

    private final BoardProjectService projectService;
    private final CurrentUserService currentUserService;

    public ProjectController(BoardProjectService projectService, CurrentUserService currentUserService) {
        this.projectService = projectService;
        this.currentUserService = currentUserService;
    }

    /** 导出当前画布为项目文件；expectedRevision 不匹配时返回 409，不返回混合版本 */
    @PostMapping("/boards/{boardId}/project/export")
    public Result<ProjectFile> export(@PathVariable UUID boardId,
            @RequestBody(required = false) ProjectExportRequest body, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("导出项目文件请求：boardId={} expectedRevision={}", boardId,
                body == null ? null : body.expectedRevision());
        return Result.success(projectService.export(boardId, user, body));
    }

    /** 导入为新画布；请求体是项目文件原始 JSON，避免超大 base64 被二次包装 */
    @PostMapping("/projects/import")
    public Result<ProjectImportResponse> importAsNew(@RequestParam(required = false) String title,
            @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("导入项目为新画布请求：userId={} title={} bytes={}", user.id(), title,
                body == null ? 0 : body.length);
        return Result.success(projectService.importAsNew(user, body, title));
    }

    /** 覆盖当前画布；必须提交确认时的 expectedRevision */
    @PostMapping("/boards/{boardId}/project/import")
    public Result<ProjectImportResponse> importOverwrite(@PathVariable UUID boardId,
            @RequestParam long expectedRevision, @RequestBody(required = false) byte[] body,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("覆盖导入项目请求：boardId={} expectedRevision={} bytes={}", boardId, expectedRevision,
                body == null ? 0 : body.length);
        return Result.success(projectService.importOverwrite(boardId, user, expectedRevision, body));
    }
}
