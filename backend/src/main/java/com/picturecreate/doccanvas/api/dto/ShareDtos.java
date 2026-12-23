package com.picturecreate.doccanvas.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;

public final class ShareDtos {

    private ShareDtos() {
    }

    /** 生成分享链接的响应（前端拼 /share/{token} 得到完整地址；链接到期自动失效） */
    public record ShareLinkResponse(String token, Instant expiresAt) {
    }

    /** 分享画布引用的图片资产元数据，内容通过分享 token 下的公开接口读取 */
    public record SharedAssetResponse(UUID id, String mimeType, Integer width, Integer height) {
    }

    /** 公开只读读取分享画布的响应（标题 + 结构化节点/连线 + 自由元素/绑定 + 资产），不暴露内部 boardId */
    public record SharedBoardResponse(
            String title,
            List<ShapeResponse> shapes,
            List<BoardEdgeDtos.BoardEdgeResponse> edges,
            String layoutStyle,
            List<BoardCanvasDtos.CanvasElementResponse> elements,
            List<BoardCanvasDtos.CanvasBindingResponse> bindings,
            List<SharedAssetResponse> assets) {
    }
}
