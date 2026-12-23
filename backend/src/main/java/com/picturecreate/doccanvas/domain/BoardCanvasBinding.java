package com.picturecreate.doccanvas.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * 画布自由元素之间的 tldraw binding 记录。
 * 结构化连线的绑定由边结构重建，不在这里重复保存；这里只保存自由箭头的绑定关系。
 */
@Entity
@Table(name = "board_canvas_bindings", uniqueConstraints = {
        @UniqueConstraint(name = "uq_canvas_bindings_board_binding", columnNames = { "board_id", "binding_id" })
})
public class BoardCanvasBinding extends BaseEntity {

    @Column(name = "board_id", nullable = false)
    private UUID boardId;

    /** tldraw binding id（如 binding:uuid） */
    @Column(name = "binding_id", nullable = false, length = 255)
    private String bindingId;

    @Column(name = "binding_type", nullable = false, length = 64)
    private String bindingType;

    /** 完整 tldraw binding record JSON */
    @Column(name = "record_json", nullable = false, columnDefinition = "text")
    private String recordJson;

    @Column(nullable = false)
    private int version = 1;

    protected BoardCanvasBinding() {
    }

    public BoardCanvasBinding(UUID boardId, String bindingId, String bindingType, String recordJson) {
        this.boardId = boardId;
        this.bindingId = bindingId;
        this.bindingType = bindingType;
        this.recordJson = recordJson;
    }

    public UUID getBoardId() {
        return boardId;
    }

    public String getBindingId() {
        return bindingId;
    }

    public String getBindingType() {
        return bindingType;
    }

    public String getRecordJson() {
        return recordJson;
    }

    public int getVersion() {
        return version;
    }

    /** 绑定内容变化时更新字段并递增版本 */
    public void touch(String bindingType, String recordJson) {
        this.bindingType = bindingType;
        this.recordJson = recordJson;
        this.version++;
    }
}
