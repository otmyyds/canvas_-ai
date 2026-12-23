package com.picturecreate.doccanvas.domain;

/**
 * 资料向量化状态：用于前端/AI 工具感知资料是否可检索。
 */
public enum VectorStatus {
    /** 待向量化 */
    PENDING,
    /** 正在计算 embedding */
    VECTORIZING,
    /** 已写入可检索的 chunk */
    READY,
    /** 向量化失败（可手动重建） */
    FAILED
}
