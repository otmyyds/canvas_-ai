package com.picturecreate.doccanvas.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 项目文件 .doccanvas.json 规范 v1 的传输对象。
 * 项目文件是交换格式：导出从规范化画布生成，导入再写回规范化表，不直接作为在线存储。
 */
public final class ProjectDtos {

    public static final String FORMAT = "doc-canvas-project";
    public static final int VERSION = 1;

    private ProjectDtos() {
    }

    /** 画布相机（tldraw camera） */
    public record ProjectCamera(Double x, Double y, Double z) {
    }

    /** 结构化节点：保留 level/collapsed/visual/manualSize 等后端语义 */
    public record ProjectShape(
            UUID id,
            String title,
            String shape,
            Integer level,
            Double x,
            Double y,
            Double width,
            Double height,
            Map<String, String> visual,
            Boolean collapsed,
            Boolean manualSize) {
    }

    /** 结构化连线：保留 sortOrder/side 等排序和逻辑图语义 */
    public record ProjectEdge(
            UUID id,
            UUID fromShapeId,
            UUID toShapeId,
            String label,
            String style,
            String color,
            Integer weight,
            Integer sortOrder,
            String side) {
    }

    public record ProjectGraph(List<ProjectShape> shapes, List<ProjectEdge> edges) {
    }

    /** 自由元素、绑定和资产引用记录 */
    public record ProjectCanvas(Integer tldrawFileFormatVersion, Map<String, Object> schema,
            List<JsonNode> records) {
    }

    /** 图片资产：二进制以 base64 内嵌，只包含当前画布实际使用的图片 */
    public record ProjectAsset(UUID id, String mimeType, Integer width, Integer height, String data) {
    }

    public record ProjectBoard(String title, String layoutStyle, String radialLayoutJson, ProjectCamera camera) {
    }

    public record ProjectFile(
            String format,
            Integer version,
            String appVersion,
            UUID sourceBoardId,
            Long sourceRevision,
            Instant exportedAt,
            ProjectBoard board,
            ProjectGraph graph,
            ProjectCanvas canvas,
            List<ProjectAsset> assets) {
    }

    public record ProjectExportRequest(ProjectCamera camera, Long expectedRevision) {
    }

    public record ProjectImportResponse(UUID boardId, long revision, String title, ProjectCamera camera,
            String layoutStyle) {
    }
}
