package com.picturecreate.doccanvas.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.DynamicUpdate;

/**
 * 画布（board）实体，对应 boards 表。
 * 画布是内容的顶层容器：包含图形节点、连线、快照、资料。
 * 数据按 owner 隔离（每张画布只有一个所有者）。
 */
@Entity
@Table(name = "boards")
@DynamicUpdate
public class Board extends BaseEntity {

    /** 画布所有者用户 id（数据隔离依据） */
    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    /** 画布标题（默认"未命名画布"） */
    @Column(nullable = false)
    private String title;

    /** 可见性：PRIVATE 私有 / SHARED_READONLY 只读分享（默认私有） */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BoardVisibility visibility = BoardVisibility.PRIVATE;

    /** 思维导图排布风格（默认树形图；节点过多时只能使用逻辑图） */
    @Enumerated(EnumType.STRING)
    @Column(name = "layout_style", nullable = false, length = 16)
    private BoardLayoutStyle layoutStyle = BoardLayoutStyle.RADIAL;

    /** 树形图排列记忆 JSON：切到逻辑图前保存，切回且结构未变时还原 */
    @Column(name = "radial_layout_json")
    private String radialLayoutJson;

    /** 画布封面文件 key（本地/S3） */
    @Column(name = "cover_key")
    private String coverKey;

    /** 画布封面 MIME */
    @Column(name = "cover_mime", length = 64)
    private String coverMime;

    /** 画布封面版本：每次更新递增，前端用它做缓存失效 */
    @Column(name = "cover_version", nullable = false)
    private int coverVersion;

    /** 画布内容版本：每次内容/结构修改递增，供增量协议和项目导入冲突检测使用 */
    @Column(nullable = false)
    private long revision;

    /** 乐观锁版本：防止并发更新互相覆盖 */
    @Version
    @Column(nullable = false)
    private long version;

    protected Board() {
    }

    public Board(UUID ownerId, String title) {
        this.ownerId = ownerId;
        this.title = title;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getTitle() {
        return title;
    }

    public BoardVisibility getVisibility() {
        return visibility;
    }

    public BoardLayoutStyle getLayoutStyle() {
        return layoutStyle;
    }

    public String getRadialLayoutJson() {
        return radialLayoutJson;
    }

    public void changeLayoutStyle(BoardLayoutStyle layoutStyle) {
        this.layoutStyle = layoutStyle;
    }

    public void rememberRadialLayout(String radialLayoutJson) {
        this.radialLayoutJson = radialLayoutJson;
    }

    public String getCoverKey() {
        return coverKey;
    }

    public String getCoverMime() {
        return coverMime;
    }

    public int getCoverVersion() {
        return coverVersion;
    }

    public long getRevision() {
        return revision;
    }

    /** 内容修改后递增；调用方必须处于画布行锁/写事务内 */
    public void bumpRevision() {
        revision++;
    }

    /** 与数据库原子递增后的 revision 对齐，避免持久化上下文里的旧值覆盖新值 */
    public void syncRevision(long revision) {
        this.revision = revision;
    }

    /** 更新封面并递增版本，返回旧 key 供事务提交后清理 */
    public String updateCover(String coverKey, String coverMime) {
        String previous = this.coverKey;
        this.coverKey = coverKey;
        this.coverMime = coverMime;
        this.coverVersion++;
        return previous;
    }

    /** 清除封面，返回旧 key 供事务提交后清理 */
    public String clearCover() {
        String previous = this.coverKey;
        this.coverKey = null;
        this.coverMime = null;
        this.coverVersion++;
        return previous;
    }

    public void rename(String title) {
        this.title = title;
    }

    public void setVisibility(BoardVisibility visibility) {
        this.visibility = visibility;
    }
}
