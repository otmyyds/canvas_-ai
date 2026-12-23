package com.picturecreate.doccanvas.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * 画布自由元素（tldraw shape 记录）的规范化存储。
 * 结构化节点和连线仍以 shapes / board_edges 为准；这里保存手绘、文本、箭头、图片等
 * 非结构化元素。record_json 保存完整的 tldraw shape record，x/y/width/height 用于后续视口查询。
 */
@Entity
@Table(name = "board_canvas_elements", uniqueConstraints = {
        @UniqueConstraint(name = "uq_canvas_elements_board_element", columnNames = { "board_id", "element_id" })
})
public class BoardCanvasElement extends BaseEntity {

    @Column(name = "board_id", nullable = false)
    private UUID boardId;

    /** tldraw 元素 id（如 shape:uuid） */
    @Column(name = "element_id", nullable = false, length = 255)
    private String elementId;

    /** tldraw shape 类型（geo/text/arrow/image/draw/frame 等） */
    @Column(name = "element_type", nullable = false, length = 64)
    private String elementType;

    /** 完整 tldraw shape record JSON */
    @Column(name = "record_json", nullable = false, columnDefinition = "text")
    private String recordJson;

    @Column
    private Double x;

    @Column
    private Double y;

    @Column
    private Double width;

    @Column
    private Double height;

    /** 图片元素引用的后端 Asset id */
    @Column(name = "asset_id")
    private UUID assetId;

    @Column(nullable = false)
    private int version = 1;

    protected BoardCanvasElement() {
    }

    public BoardCanvasElement(UUID boardId, String elementId, String elementType, String recordJson,
            Double x, Double y, Double width, Double height, UUID assetId) {
        this.boardId = boardId;
        this.elementId = elementId;
        this.elementType = elementType;
        this.recordJson = recordJson;
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.assetId = assetId;
    }

    public UUID getBoardId() {
        return boardId;
    }

    public String getElementId() {
        return elementId;
    }

    public String getElementType() {
        return elementType;
    }

    public String getRecordJson() {
        return recordJson;
    }

    public Double getX() {
        return x;
    }

    public Double getY() {
        return y;
    }

    public Double getWidth() {
        return width;
    }

    public Double getHeight() {
        return height;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public int getVersion() {
        return version;
    }

    public void touch(String recordJson, String elementType, Double x, Double y, Double width, Double height,
            UUID assetId) {
        this.recordJson = recordJson;
        this.elementType = elementType;
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.assetId = assetId;
        this.version++;
    }
}
