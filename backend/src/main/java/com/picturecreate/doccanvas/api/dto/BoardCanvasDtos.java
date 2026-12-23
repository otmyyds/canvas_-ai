package com.picturecreate.doccanvas.api.dto;

import java.util.List;
import java.util.UUID;

import com.picturecreate.doccanvas.api.ShapeController.ShapeResponse;
import com.picturecreate.doccanvas.api.dto.BoardEdgeDtos.BoardEdgeResponse;

/** 画布读取和自由元素保存 DTO。结构化节点/连线仍由 shapes/board_edges 提供。 */
public final class BoardCanvasDtos {

    private BoardCanvasDtos() {
    }

    public record CanvasElementResponse(
            String elementId,
            String elementType,
            String recordJson,
            Double x,
            Double y,
            Double width,
            Double height,
            UUID assetId,
            int version) {
    }

    public record CanvasBindingResponse(
            String bindingId,
            String bindingType,
            String recordJson) {
    }

    public record BoardCanvasResponse(
            long revision,
            List<ShapeResponse> shapes,
            List<BoardEdgeResponse> edges,
            List<CanvasElementResponse> elements,
            List<CanvasBindingResponse> bindings) {
    }

    public record CanvasElementRequest(
            String elementId,
            String elementType,
            String recordJson,
            Double x,
            Double y,
            Double width,
            Double height,
            UUID assetId,
            Integer version) {
    }

    public record CanvasBindingRequest(
            String bindingId,
            String bindingType,
            String recordJson) {
    }

    public record BoardCanvasSaveRequest(
            Long expectedRevision,
            List<CanvasElementRequest> elements,
            List<CanvasBindingRequest> bindings) {
    }

    public record CanvasElementVersion(
            String elementId,
            int version) {
    }

    public record CanvasRevisionResponse(
            long revision,
            List<CanvasElementVersion> elementVersions) {
    }
}
