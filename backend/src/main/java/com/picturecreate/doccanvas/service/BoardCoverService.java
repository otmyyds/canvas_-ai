package com.picturecreate.doccanvas.service;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.picturecreate.doccanvas.common.ImageDecoder;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObject;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectSummary;

/**
 * 画布封面：前端把画布导出成缩略图上传，后端重新编码并保存。
 * 封面独立存储，不进入 assets 列表，避免出现在画布图片中。
 *
 * 并发与生命周期约定：
 * - 图片校验/解码/上传在事务外执行，短事务内锁画布行、校验编辑守卫并更新 cover_key；
 * - 事务提交后只删除被替换的旧 cover_key，不再整前缀 LIST+DELETE；
 * - 定时清理扫描 covers/ 下未被任何 boards.cover_key 引用且超过 1 小时的对象，兜底异常残留。
 */
@Service
public class BoardCoverService {

    private static final Logger log = LoggerFactory.getLogger(BoardCoverService.class);
    private static final long MAX_COVER_BYTES = 1024 * 1024;
    private static final Duration ORPHAN_AGE = Duration.ofHours(1);

    private final BoardService boardService;
    private final BoardRepository boardRepository;
    private final ObjectStorageService objectStorageService;
    private final BoardEditingGuard editingGuard;
    private final TransactionTemplate transactionTemplate;

    public BoardCoverService(BoardService boardService, BoardRepository boardRepository,
            ObjectStorageService objectStorageService, BoardEditingGuard editingGuard,
            TransactionTemplate transactionTemplate) {
        this.boardService = boardService;
        this.boardRepository = boardRepository;
        this.objectStorageService = objectStorageService;
        this.editingGuard = editingGuard;
        this.transactionTemplate = transactionTemplate;
    }

    public Board updateCover(UUID boardId, CurrentUser user, MultipartFile file) {
        // 提前校验归属，避免为无权访问的画布做图片解码与上传
        boardService.getOwned(boardId, user);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择封面图片");
        }
        if (file.getSize() > MAX_COVER_BYTES) {
            throw new IllegalArgumentException("封面图片不能超过 1MB");
        }
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (!contentType.equals("image/png") && !contentType.equals("image/jpeg")
                && !contentType.equals("image/jpg")) {
            throw new IllegalArgumentException("封面只支持 PNG 或 JPEG 图片");
        }

        byte[] source;
        try {
            source = file.getBytes();
        } catch (IOException exception) {
            throw new IllegalArgumentException("读取封面图片失败", exception);
        }
        BufferedImage image;
        try {
            image = ImageDecoder.readBounded(source, 1280, 800, 1280L * 800L);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }

        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, "png", encoded)) {
                throw new IllegalStateException("封面图片编码失败");
            }
        } catch (IOException exception) {
            throw new IllegalStateException("封面图片编码失败", exception);
        }
        byte[] bytes = encoded.toByteArray();
        if (bytes.length > MAX_COVER_BYTES) {
            throw new IllegalArgumentException("封面处理后仍然超过 1MB");
        }

        String key = "covers/%s/%s.png".formatted(boardId, UUID.randomUUID());
        StoredObject stored;
        try {
            stored = objectStorageService.put(key, "image/png", bytes.length,
                    new ByteArrayInputStream(bytes));
        } catch (IOException exception) {
            throw new IllegalStateException("存储封面失败：" + exception.getMessage(), exception);
        }

        CoverUpdateResult result;
        try {
            result = transactionTemplate.execute(status -> {
                Board board = boardService.lockOwned(boardId, user.id());
                editingGuard.assertEditable(boardId);
                String previousKey = board.updateCover(stored.key(), stored.contentType());
                return new CoverUpdateResult(board.getCoverVersion(), previousKey);
            });
        } catch (RuntimeException exception) {
            // 短事务失败时刚上传的对象不会被引用，立即尽力删除，失败留给孤儿清理兜底
            try {
                objectStorageService.delete(stored.key());
            } catch (Exception cleanupException) {
                log.warn("删除上传失败后的封面对象失败：key={} error={}", stored.key(), cleanupException.getMessage());
            }
            throw exception;
        }
        deleteAfterCommit(result.previousKey());
        log.info("画布封面已更新：boardId={} key={} version={} previousKey={}", boardId, stored.key(),
                result.coverVersion(), result.previousKey());
        return boardService.getOwned(boardId, user);
    }

    private record CoverUpdateResult(int coverVersion, String previousKey) {
    }

    @Transactional(readOnly = true)
    public StoredObjectContent readCover(UUID boardId, CurrentUser user) {
        Board board = boardService.getOwned(boardId, user);
        if (board.getCoverKey() == null || board.getCoverKey().isBlank()) {
            throw new NotFoundException("画布还没有封面");
        }
        return objectStorageService.get(board.getCoverKey());
    }

    @Transactional
    public void deleteCover(UUID boardId, CurrentUser user) {
        Board board = boardService.lockOwned(boardId, user.id());
        editingGuard.assertEditable(boardId);
        String previousKey = board.clearCover();
        deleteAfterCommit(previousKey);
        log.info("画布封面已删除：boardId={} previousKey={}", boardId, previousKey);
    }

    /** 定时清理孤儿封面：只删除不被任何 boards.cover_key 引用且超过 1 小时的对象 */
    @Scheduled(initialDelayString = "${app.cover.orphan-cleanup-initial-delay-ms:600000}",
            fixedDelayString = "${app.cover.orphan-cleanup-interval-ms:3600000}")
    public void cleanupOrphanCovers() {
        try {
            int removed = cleanupOrphans(Instant.now().minus(ORPHAN_AGE));
            if (removed > 0) {
                log.info("孤儿封面清理完成：删除 {} 个对象", removed);
            }
        } catch (Exception exception) {
            log.warn("孤儿封面清理失败：{}", exception.getMessage());
        }
    }

    /** 供测试/手动调用：删除早于 olderThan 且未被引用的 covers/ 对象，返回删除数量 */
    public int cleanupOrphans(Instant olderThan) {
        Set<String> referenced = new HashSet<>(boardRepository.findAllCoverKeys());
        List<StoredObjectSummary> objects = objectStorageService.list("covers/");
        int removed = 0;
        for (StoredObjectSummary object : objects) {
            if (referenced.contains(object.key())) {
                continue;
            }
            if (object.lastModified() == null || !object.lastModified().isBefore(olderThan)) {
                continue;
            }
            try {
                objectStorageService.delete(object.key());
                removed++;
            } catch (Exception exception) {
                log.warn("删除孤儿封面失败：key={} error={}", object.key(), exception.getMessage());
            }
        }
        return removed;
    }

    private void deleteAfterCommit(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteQuietly(key);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteQuietly(key);
            }
        });
    }

    private void deleteQuietly(String key) {
        try {
            objectStorageService.delete(key);
        } catch (Exception exception) {
            log.warn("清理旧封面文件失败：key={} error={}", key, exception.getMessage());
        }
    }
}
