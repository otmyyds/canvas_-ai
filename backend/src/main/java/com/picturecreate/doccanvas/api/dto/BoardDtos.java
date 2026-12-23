package com.picturecreate.doccanvas.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardLayoutStyle;
import com.picturecreate.doccanvas.domain.BoardVisibility;

public final class BoardDtos {

    private BoardDtos() {
    }

    public record BoardRequest(String title) {
    }

    /** 切换思维导图排布风格：RADIAL 树形图 / LOGIC 逻辑图 + 期望内容版本 */
    public record BoardLayoutRequest(String layoutStyle, Long expectedRevision) {
    }

    public record BoardResponse(UUID id, String title, BoardVisibility visibility, BoardLayoutStyle layoutStyle,
            int radialMaxNodes, int coverVersion, boolean hasCover, long revision, Instant createdAt, Instant updatedAt) {
        public static BoardResponse from(Board board, int radialMaxNodes) {
            String coverKey = board.getCoverKey();
            return new BoardResponse(board.getId(), board.getTitle(), board.getVisibility(), board.getLayoutStyle(),
                    radialMaxNodes, board.getCoverVersion(), coverKey != null && !coverKey.isBlank(), board.getRevision(),
                    board.getCreatedAt(), board.getUpdatedAt());
        }
    }

    /** 切换布局风格响应：最新画布 + revision + 重排后的全部变更节点 */
    public record BoardLayoutUpdateResponse(BoardResponse board, long revision, List<ShapeResponse> changedShapes) {
    }

    /** 首页画布分页结果：page 从 1 开始，totalPages 为总页数 */
    public record BoardPageResponse(List<BoardResponse> items, int page, int size, long total, int totalPages) {
    }
}
