package com.picturecreate.doccanvas.api;

import org.springframework.context.annotation.Profile;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.picturecreate.doccanvas.api.dto.ShareDtos.ShareLinkResponse;
import com.picturecreate.doccanvas.api.dto.ShareDtos.SharedBoardResponse;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;
import com.picturecreate.doccanvas.service.ShareService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 分享链接接口。
 * - POST /api/boards/{boardId}/share → owner 生成只读分享链接（需登录）
 * - GET  /api/share/{token}          → 凭 token 只读读取分享画布（公开，SecurityConfig 放行）
 */
@Profile("!lite")
@RestController
public class ShareController {

    private final ShareService shareService;
    private final CurrentUserService currentUserService;

    public ShareController(ShareService shareService, CurrentUserService currentUserService) {
        this.shareService = shareService;
        this.currentUserService = currentUserService;
    }

    @PostMapping("/api/boards/{boardId}/share")
    public Result<ShareLinkResponse> createShareLink(@PathVariable UUID boardId, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        return Result.success(shareService.createShareLink(boardId, user));
    }

    @GetMapping("/api/share/{token}")
    public Result<SharedBoardResponse> readSharedBoard(@PathVariable String token) {
        return Result.success(shareService.readSharedBoard(token));
    }

    @DeleteMapping("/api/boards/{boardId}/share/{token}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeShareLink(@PathVariable UUID boardId, @PathVariable String token,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        shareService.revokeShareLink(boardId, token, user);
    }

    @GetMapping("/api/share/{token}/assets/{assetId}/content")
    public ResponseEntity<byte[]> readSharedAsset(@PathVariable String token, @PathVariable UUID assetId) {
        StoredObjectContent content = shareService.readSharedAsset(token, assetId);
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType(content.contentType()))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(content.bytes());
    }
}
