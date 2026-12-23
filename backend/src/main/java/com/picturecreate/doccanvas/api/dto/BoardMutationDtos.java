package com.picturecreate.doccanvas.api.dto;

import java.util.List;
import java.util.UUID;

import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;
import com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse;

/** 手动编辑画布结构后的统一增量响应：revision + 变更/删除的元素 id */
public final class BoardMutationDtos {

    private BoardMutationDtos() {
    }

    public record BoardMutationResponse(
            long revision,
            List<ShapeResponse> changedShapes,
            List<BoardEdgeResponse> changedEdges,
            List<UUID> removedShapeIds,
            List<UUID> removedEdgeIds) {
    }
}
