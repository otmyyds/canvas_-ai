package com.picturecreate.doccanvas.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 结构补丁的请求与输入模型。
 * 撤销/重做时前端根据操作前后的完整结构快照计算差异，
 * 后端按原始 id 精确增删改节点与连线，避免重新建房产生新 id 破坏绑定与后续撤销链。
 */
public final class StructurePatchDtos {

    private StructurePatchDtos() {
    }

    public record StructurePatchRequest(
            Long expectedRevision,
            List<PatchShape> upsertShapes,
            List<UUID> removeShapeIds,
            List<PatchEdge> upsertEdges,
            List<UUID> removeEdgeIds) {
    }

    public record PatchShape(
            UUID id,
            UUID boardId,
            String title,
            String shape,
            Integer level,
            Double x,
            Double y,
            Double width,
            Double height,
            Map<String, String> visual,
            Boolean collapsed,
            Boolean manualSize,
            Instant createdAt) {
    }

    public record PatchEdge(
            UUID id,
            UUID boardId,
            UUID fromShapeId,
            UUID toShapeId,
            String label,
            String style,
            String color,
            Integer weight,
            Integer sortOrder,
            String side,
            Instant createdAt) {
    }
}
