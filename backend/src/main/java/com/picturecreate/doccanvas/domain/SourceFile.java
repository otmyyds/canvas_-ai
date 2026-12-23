package com.picturecreate.doccanvas.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

/**
 * 上传资料文件实体，对应 source_files 表。
 * 文件本体存 RustFS（storageKey 指向），DB 记录元数据 + 解析结果。
 * 文本类文件（TXT/MD/PDF/DOCX）上传时自动解析为 textExcerpt，作为 AI 上下文。
 */
@Entity
@Table(name = "source_files")
public class SourceFile extends BaseEntity {

    /** 所属画布 id */
    @Column(name = "board_id", nullable = false)
    private UUID boardId;

    /** 上传用户 id */
    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    /** RustFS 对象存储中的 key（定位文件本体） */
    @Column(name = "storage_key", nullable = false)
    private String storageKey;

    /** 原始文件名 */
    @Column(nullable = false)
    private String filename;

    /** MIME 类型（text/plain, application/pdf 等） */
    @Column(name = "mime_type", nullable = false)
    private String mimeType;

    /** 文件大小（字节） */
    @Column(nullable = false)
    private long size;

    /** 解析出的纯文本内容（TXT/MD 直接读，PDF/DOCX 提取后存这里） */
    @Column(name = "text_excerpt", columnDefinition = "text")
    private String textExcerpt;

    /** 解析状态：PENDING 待解析 / READY 已解析 / FAILED 失败 */
    @Enumerated(EnumType.STRING)
    @Column(name = "parse_status", nullable = false)
    private FileParseStatus parseStatus = FileParseStatus.PENDING;

    /** 向量化状态：PENDING / VECTORIZING / READY / FAILED */
    @Enumerated(EnumType.STRING)
    @Column(name = "vector_status", nullable = false)
    private VectorStatus vectorStatus = VectorStatus.PENDING;

    /** 最近一次向量化失败原因（成功时清空） */
    @Column(name = "vector_error", length = 1000)
    private String vectorError;

    protected SourceFile() {
    }

    public SourceFile(UUID boardId, UUID ownerId, String storageKey, String filename, String mimeType, long size) {
        this.boardId = boardId;
        this.ownerId = ownerId;
        this.storageKey = storageKey;
        this.filename = filename;
        this.mimeType = mimeType;
        this.size = size;
    }

    public UUID getBoardId() {
        return boardId;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public String getFilename() {
        return filename;
    }

    public String getMimeType() {
        return mimeType;
    }

    public long getSize() {
        return size;
    }

    public String getTextExcerpt() {
        return textExcerpt;
    }

    public FileParseStatus getParseStatus() {
        return parseStatus;
    }

    /** 解析成功：把纯文本内容写入 text_excerpt 并置为 READY */
    public void markParsed(String parsedText) {
        this.textExcerpt = parsedText;
        this.parseStatus = FileParseStatus.READY;
    }

    /** 解析失败 */
    public void markParseFailed() {
        this.parseStatus = FileParseStatus.FAILED;
    }

    public VectorStatus getVectorStatus() {
        return vectorStatus;
    }

    public String getVectorError() {
        return vectorError;
    }

    /** 开始向量化：清除上次错误原因 */
    public void markVectorizing() {
        this.vectorStatus = VectorStatus.VECTORIZING;
        this.vectorError = null;
    }

    /** 向量化成功：chunk 已落库可检索 */
    public void markVectorReady() {
        this.vectorStatus = VectorStatus.READY;
        this.vectorError = null;
    }

    /** 向量化失败：记录错误原因，供前端提示与手动重建 */
    public void markVectorFailed(String error) {
        this.vectorStatus = VectorStatus.FAILED;
        this.vectorError = error == null ? null : (error.length() > 1000 ? error.substring(0, 1000) : error);
    }

    /** 手动重建：恢复为待处理状态 */
    public void markVectorPending() {
        this.vectorStatus = VectorStatus.PENDING;
        this.vectorError = null;
    }
}
