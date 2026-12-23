package com.picturecreate.doccanvas.service;

import org.springframework.context.annotation.Profile;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasBindingResponse;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementResponse;
import com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse;
import com.picturecreate.doccanvas.api.dto.ShareDtos.ShareLinkResponse;
import com.picturecreate.doccanvas.api.dto.ShareDtos.SharedAssetResponse;
import com.picturecreate.doccanvas.api.dto.ShareDtos.SharedBoardResponse;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.ShareLink;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.repository.ShareLinkRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;

/**
 * 分享服务：生成只读分享链接 + 凭 token 读取分享画布。
 * 分享内容（标题/图形节点/连线/自由元素与绑定）为只读视图，不暴露写接口。
 */
@Profile("!lite")
@Service
public class ShareService {

    private static final Logger log = LoggerFactory.getLogger(ShareService.class);

    /** 权限固定只读 */
    private static final String PERMISSION_READONLY = "READONLY";

    private final ShareLinkRepository shareLinkRepository;
    private final BoardRepository boardRepository;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;
    private final AssetRepository assetRepository;
    private final ObjectStorageService objectStorageService;

    /** 分享链接默认有效期（天），到期自动失效，owner 也可手动撤销 */
    @Value("${app.share.ttl-days:7}")
    private long shareTtlDays;

    public ShareService(ShareLinkRepository shareLinkRepository, BoardRepository boardRepository,
            ShapeRepository shapeRepository, BoardEdgeRepository edgeRepository,
            BoardCanvasElementRepository elementRepository,
            BoardCanvasBindingRepository bindingRepository, AssetRepository assetRepository,
            ObjectStorageService objectStorageService) {
        this.shareLinkRepository = shareLinkRepository;
        this.boardRepository = boardRepository;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
        this.assetRepository = assetRepository;
        this.objectStorageService = objectStorageService;
    }

    /** 为画布生成只读分享链接（仅 owner 可生成），链接带默认有效期 */
    @Transactional
    public ShareLinkResponse createShareLink(UUID boardId, CurrentUser user) {
        boardRepository.findByIdAndOwnerId(boardId, user.id())
                .orElseThrow(() -> new NotFoundException("画布不存在"));
        String token = UUID.randomUUID().toString().replace("-", "");
        Instant expiresAt = Instant.now().plus(Duration.ofDays(Math.max(1, shareTtlDays)));
        shareLinkRepository.save(new ShareLink(boardId, user.id(), token, PERMISSION_READONLY, expiresAt));
        log.info("生成分享链接：boardId={} token={} expiresAt={}", boardId, maskToken(token), expiresAt);
        return new ShareLinkResponse(token, expiresAt);
    }

    /** 撤销分享链接：校验画布归属与链接归属，删除后立即失效 */
    @Transactional
    public void revokeShareLink(UUID boardId, String token, CurrentUser user) {
        boardRepository.findByIdAndOwnerId(boardId, user.id())
                .orElseThrow(() -> new NotFoundException("画布不存在"));
        ShareLink link = shareLinkRepository.findByTokenAndBoardIdAndOwnerId(token, boardId, user.id())
                .orElseThrow(() -> new NotFoundException("分享链接不存在"));
        shareLinkRepository.delete(link);
        log.info("已撤销分享链接：boardId={} token={}", boardId, maskToken(token));
    }

    /** 凭 token 读取分享画布的只读内容（公开，无需登录） */
    @Transactional(readOnly = true)
    public SharedBoardResponse readSharedBoard(String token) {
        Board board = resolveSharedBoard(token);
        List<ShapeResponse> shapes = shapeRepository.findByBoardIdOrderByCreatedAtAsc(board.getId()).stream()
                .map(ShapeResponse::from)
                .toList();
        List<BoardEdgeResponse> edges = edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(board.getId()).stream()
                .map(BoardEdgeResponse::from)
                .toList();
        List<CanvasElementResponse> elements = elementRepository.findByBoardIdOrderByCreatedAtAsc(board.getId())
                .stream()
                .map(element -> new CanvasElementResponse(element.getElementId(), element.getElementType(),
                        element.getRecordJson(), element.getX(), element.getY(), element.getWidth(),
                        element.getHeight(), element.getAssetId(), element.getVersion()))
                .toList();
        List<CanvasBindingResponse> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(board.getId())
                .stream()
                .map(binding -> new CanvasBindingResponse(binding.getBindingId(), binding.getBindingType(),
                        binding.getRecordJson()))
                .toList();
        List<SharedAssetResponse> assets = assetRepository
                .findByBoardIdAndOwnerIdOrderByCreatedAtAsc(board.getId(), board.getOwnerId()).stream()
                .map(asset -> new SharedAssetResponse(asset.getId(), asset.getMimeType(), asset.getWidth(),
                        asset.getHeight()))
                .toList();
        log.info("读取分享画布：token={} 图形数={} 连线数={} 自由元素={} 图片={}", maskToken(token),
                shapes.size(), edges.size(), elements.size(), assets.size());
        return new SharedBoardResponse(board.getTitle(), shapes, edges,
                board.getLayoutStyle().name(), elements, bindings, assets);
    }

    /** 分享页读取图片内容：必须持有该画布的有效分享 token，且资产属于该画布 */
    @Transactional(readOnly = true)
    public StoredObjectContent readSharedAsset(String token, UUID assetId) {
        Board board = resolveSharedBoard(token);
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new NotFoundException("图片资产不存在"));
        if (!asset.getBoardId().equals(board.getId())) {
            throw new NotFoundException("图片资产不存在");
        }
        return objectStorageService.get(asset.getStorageKey());
    }

    private Board resolveSharedBoard(String token) {
        ShareLink link = shareLinkRepository.findByToken(token)
                .orElseThrow(() -> new NotFoundException("分享链接不存在或已失效"));
        if (link.getExpiresAt() == null || !link.getExpiresAt().isAfter(Instant.now())) {
            throw new NotFoundException("分享链接已过期");
        }
        return boardRepository.findById(link.getBoardId())
                .orElseThrow(() -> new NotFoundException("画布不存在"));
    }

    /** 日志不打印完整分享 token，避免公开链接泄露到日志。 */
    private String maskToken(String token) {
        if (token == null || token.length() <= 6) {
            return "***";
        }
        return token.substring(0, 6) + "***";
    }
}
