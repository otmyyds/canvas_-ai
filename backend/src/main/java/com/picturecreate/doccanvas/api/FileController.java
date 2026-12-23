package com.picturecreate.doccanvas.api;

import org.springframework.context.annotation.Profile;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.picturecreate.doccanvas.api.dto.FileResponse;
import com.picturecreate.doccanvas.common.Result;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.CurrentUserService;
import com.picturecreate.doccanvas.service.FileService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;
import com.picturecreate.doccanvas.domain.SourceFile;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 文件（SourceFile）接口控制器。
 *
 * 职责：画布资料文件的上传、列表、读取、删除。
 * 文件上传后存到 RustFS（S3 兼容对象存储），DB 记录元数据；
 * 文本类文件（TXT/MD/PDF/DOCX）上传时自动解析，作为 AI 上下文。
 *
 * 接口一览（前缀 /api/boards/{boardId}/files）：
 * - GET    /                → 画布下所有资料
 * - POST   /                → 上传文件（multipart）
 * - GET    /{fileId}/content → 读取文件原始内容（供图片 <img> 直链）
 * - DELETE /{fileId}         → 删除资料（连带向量 chunk）
 */
@Profile("!lite")
@RestController
@RequestMapping("/api/boards/{boardId}/files")
public class FileController {

    private static final Logger log = LoggerFactory.getLogger(FileController.class);

    private final FileService fileService;
    private final CurrentUserService currentUserService;

    public FileController(FileService fileService, CurrentUserService currentUserService) {
        this.fileService = fileService;
        this.currentUserService = currentUserService;
    }

    /** 画布下所有资料（按创建时间倒序） */
    @GetMapping
    public Result<List<FileResponse>> list(@PathVariable UUID boardId, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("查询资料列表：boardId={}", boardId);
        return Result.success(fileService.list(boardId, user).stream().map(FileResponse::from).toList());
    }

    /** 上传文件：存 RustFS + 落库元数据 + 触发文本解析（TXT/MD/PDF/DOCX） */
    @PostMapping
    public Result<FileResponse> upload(@PathVariable UUID boardId, @RequestParam("file") MultipartFile file,
            HttpServletRequest request) throws IOException {
        CurrentUser user = currentUserService.resolve(request);
        log.info("上传资料：boardId={} filename={} size={}", boardId, file.getOriginalFilename(), file.getSize());
        return Result.success(FileResponse.from(fileService.upload(boardId, user, file)));
    }

    /**
     * 读取文件原始内容。
     * 供图片 <img> 直链使用——前端在 URL 后追加 ?token=<jwt> 通过鉴权。
     */
    @GetMapping("/{fileId}/content")
    public ResponseEntity<byte[]> content(@PathVariable UUID boardId, @PathVariable UUID fileId,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("读取资料内容：boardId={} fileId={}", boardId, fileId);
        StoredObjectContent content = fileService.readContent(fileId, user);
        String contentType = content.contentType() == null ? "" : content.contentType().toLowerCase(Locale.ROOT);
        boolean inlineImage = contentType.equals("image/png") || contentType.equals("image/jpeg")
                || contentType.equals("image/jpg") || contentType.equals("image/webp")
                || contentType.equals("image/gif");
        if (!inlineImage) {
            // 非图片资料一律按附件下载，不回显客户端声明的 Content-Type，避免 HTML/SVG 被浏览器内联执行
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .header("X-Content-Type-Options", "nosniff")
                    .cacheControl(CacheControl.noCache())
                    .body(content.bytes());
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(contentType))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noCache())
                .body(content.bytes());
    }

    /**
     * 删除资料：删除 RustFS 对象 + DB 记录 + 向量 chunk。
     *
     * 必须显式声明 204：Spring 对无返回值且无 @ResponseStatus 的处理器默认回 200 + 空 body，
     * 而前端 request() 只在 204 时跳过解析，200 会拿空 body 去调 response.json() 抛 SyntaxError，
     * 用户就看到一条英文红字——此时记录其实已经删掉了，再点一次反而提示"文件不存在"。
     */
    @DeleteMapping("/{fileId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID boardId, @PathVariable UUID fileId, HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        log.info("删除资料：boardId={} fileId={}", boardId, fileId);
        fileService.delete(fileId, user);
    }

    /** 手动重建向量索引：用于向量化失败后的重试 */
    @PostMapping("/{fileId}/reindex")
    public Result<FileResponse> reindex(@PathVariable UUID boardId, @PathVariable UUID fileId,
            HttpServletRequest request) {
        CurrentUser user = currentUserService.resolve(request);
        SourceFile file = fileService.reindex(boardId, fileId, user);
        return Result.success(FileResponse.from(file));
    }
}
