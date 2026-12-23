package com.picturecreate.doccanvas.service;

import org.springframework.context.annotation.Profile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.picturecreate.doccanvas.domain.DocumentChunk;
import com.picturecreate.doccanvas.domain.SourceFile;
import com.picturecreate.doccanvas.domain.VectorStatus;
import com.picturecreate.doccanvas.repository.DocumentChunkRepository;
import com.picturecreate.doccanvas.repository.SourceFileRepository;
import com.picturecreate.doccanvas.service.ai.EmbeddingClient;

/**
 * 文档分块、向量化与检索。
 *
 * 向量化流程：先完成全部 embedding HTTP 调用（事务外），再在短事务内替换旧 chunk 并置 READY；
 * 任一步失败都写入 source_files.vector_status/vector_error 并抛出异常，由 Stream 消费者重试；
 * 重试耗尽后消费者调用 markFailed 记录最终错误，用户可通过重建接口重新入队。
 */
@Profile("!lite")
@Service
public class DocumentChunkService {

    private static final Logger log = LoggerFactory.getLogger(DocumentChunkService.class);

    /** 单块目标字符数 */
    private static final int CHUNK_SIZE = 800;
    /** 块间重叠字符数 */
    private static final int CHUNK_OVERLAP = 100;
    /** embedding API 单批最大条数（百炼限制 10） */
    private static final int EMBED_BATCH_SIZE = 10;

    private final DocumentChunkRepository chunkRepository;
    private final SourceFileRepository sourceFileRepository;
    private final EmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;

    @Value("${app.ai.rag.min-similarity:0.2}")
    private double minSimilarity;

    public DocumentChunkService(DocumentChunkRepository chunkRepository, SourceFileRepository sourceFileRepository,
            EmbeddingClient embeddingClient, PlatformTransactionManager transactionManager) {
        this.chunkRepository = chunkRepository;
        this.sourceFileRepository = sourceFileRepository;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 对某个文件的已解析文本做分块 + 向量化 + 落库。
     * 失败会更新 vector_status 并抛出异常，由 Stream 消费者重试。
     */
    public void vectorize(UUID sourceFileId, UUID boardId, UUID ownerId, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        SourceFile sourceFile = sourceFileRepository.findById(sourceFileId).orElse(null);
        if (sourceFile == null) {
            log.info("文件已删除，跳过向量化：fileId={}", sourceFileId);
            return;
        }
        try {
            updateVectorStatus(sourceFileId, VectorStatus.VECTORIZING, null);
            List<String> chunks = split(text);
            if (chunks.isEmpty()) {
                updateVectorStatus(sourceFileId, VectorStatus.READY, null);
                return;
            }
            // embedding HTTP 全部在事务外完成，避免长事务占用数据库连接
            List<String> vectors = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i += EMBED_BATCH_SIZE) {
                int end = Math.min(i + EMBED_BATCH_SIZE, chunks.size());
                List<String> batch = chunks.subList(i, end);
                List<String> batchVectors = embeddingClient.embedAll(batch);
                if (batchVectors.size() != batch.size()) {
                    throw new IllegalStateException("embedding 结果数量与 chunk 不一致（" + batchVectors.size()
                            + " vs " + batch.size() + "）");
                }
                vectors.addAll(batchVectors);
            }
            transactionTemplate.executeWithoutResult(status -> {
                // 计算 embedding 期间文件可能被删除：保存前复核，避免外键冲突
                SourceFile current = sourceFileRepository.findById(sourceFileId).orElse(null);
                if (current == null) {
                    log.info("文件已删除，放弃写入向量：fileId={}", sourceFileId);
                    return;
                }
                // 先完成 embedding 再在短事务内替换旧 chunk
                chunkRepository.deleteBySourceFileId(sourceFileId);
                for (int i = 0; i < chunks.size(); i++) {
                    chunkRepository.insertWithEmbedding(UUID.randomUUID(), sourceFileId, boardId, ownerId, i,
                            chunks.get(i), vectors.get(i));
                }
                current.markVectorReady();
                sourceFileRepository.save(current);
            });
            log.info("文档已向量化：fileId={}, chunks={}", sourceFileId, chunks.size());
        } catch (RuntimeException exception) {
            log.warn("资料向量化失败：fileId={} error={}", sourceFileId, exception.getMessage());
            updateVectorStatusQuietly(sourceFileId, VectorStatus.FAILED, exception.getMessage());
            throw exception;
        }
    }

    /** Stream 消费者重试耗尽后的最终失败标记 */
    public void markFailed(UUID sourceFileId, String error) {
        updateVectorStatusQuietly(sourceFileId, VectorStatus.FAILED, error);
        log.error("向量化失败（重试已耗尽）：sourceFileId={} error={}", sourceFileId, error);
    }

    private void updateVectorStatus(UUID sourceFileId, VectorStatus status, String error) {
        transactionTemplate.executeWithoutResult(tx -> {
            SourceFile file = sourceFileRepository.findById(sourceFileId).orElse(null);
            if (file == null) {
                return;
            }
            if (status == VectorStatus.FAILED) {
                file.markVectorFailed(error);
            } else if (status == VectorStatus.READY) {
                file.markVectorReady();
            } else if (status == VectorStatus.VECTORIZING) {
                file.markVectorizing();
            }
            sourceFileRepository.save(file);
        });
    }

    private void updateVectorStatusQuietly(UUID sourceFileId, VectorStatus status, String error) {
        try {
            updateVectorStatus(sourceFileId, status, error);
        } catch (RuntimeException exception) {
            log.warn("更新向量化状态失败：fileId={} status={} error={}", sourceFileId, status,
                    exception.getMessage());
        }
    }

    /** 按固定长度切块，保留自然换行边界 */
    List<String> split(String text) {
        List<String> result = new ArrayList<>();
        String normalized = text.replace("\r\n", "\n");
        int length = normalized.length();
        int start = 0;
        while (start < length) {
            int end = Math.min(start + CHUNK_SIZE, length);
            // 尽量在换行处断开，避免单词/句子被截断
            if (end < length) {
                int newline = normalized.lastIndexOf('\n', end);
                if (newline > start && end - newline < CHUNK_SIZE / 2) {
                    end = newline;
                }
            }
            String chunk = normalized.substring(start, end).trim();
            if (!chunk.isEmpty()) {
                result.add(chunk);
            }
            if (end >= length) {
                break;
            }
            start = Math.max(start + 1, end - CHUNK_OVERLAP);
        }
        return result;
    }

    /**
     * 相似度检索，返回按相似度降序排列的 chunk 实体（保持 SQL 返回顺序）。
     * 检索 embedding 失败时降级为无命中，不影响 Agent 继续处理其他工具。
     */
    public List<DocumentChunk> search(UUID boardId, UUID ownerId, String query, int topK) {
        String queryVector;
        try {
            queryVector = embeddingClient.embed(query);
        } catch (RuntimeException exception) {
            log.warn("检索 embedding 失败，本次返回空结果：boardId={} error={}", boardId, exception.getMessage());
            return List.of();
        }
        if (queryVector == null) {
            return List.of();
        }
        double threshold = Math.max(0.0, Math.min(minSimilarity, 1.0));
        List<UUID> ids = chunkRepository.searchIdsByVector(boardId, ownerId, queryVector, threshold,
                Math.max(1, topK));
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, DocumentChunk> byId = new LinkedHashMap<>();
        chunkRepository.findAllById(ids).forEach(chunk -> byId.put(chunk.getId(), chunk));
        // findAllById 不保证顺序，按 SQL 相似度顺序回填，避免截断时丢掉最相关片段
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }
}
