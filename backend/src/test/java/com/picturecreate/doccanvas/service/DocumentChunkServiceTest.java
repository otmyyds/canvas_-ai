package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.picturecreate.doccanvas.domain.DocumentChunk;
import com.picturecreate.doccanvas.domain.SourceFile;
import com.picturecreate.doccanvas.domain.VectorStatus;
import com.picturecreate.doccanvas.repository.DocumentChunkRepository;
import com.picturecreate.doccanvas.repository.SourceFileRepository;
import com.picturecreate.doccanvas.service.ai.EmbeddingClient;
import com.picturecreate.doccanvas.support.NoopTransactionManager;

@ExtendWith(MockitoExtension.class)
@DisplayName("文档向量化与检索")
class DocumentChunkServiceTest {

    @Mock
    private DocumentChunkRepository chunkRepository;
    @Mock
    private SourceFileRepository sourceFileRepository;
    @Mock
    private EmbeddingClient embeddingClient;

    private DocumentChunkService service;

    private final UUID fileId = UUID.randomUUID();
    private final UUID boardId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new DocumentChunkService(chunkRepository, sourceFileRepository, embeddingClient,
                new NoopTransactionManager());
        ReflectionTestUtils.setField(service, "minSimilarity", 0.25);
    }

    private SourceFile file() {
        SourceFile file = new SourceFile(boardId, ownerId, "files/a.txt", "a.txt", "text/plain", 5);
        ReflectionTestUtils.setField(file, "id", fileId);
        return file;
    }

    @Test
    @DisplayName("向量化成功：embedding 完成后替换旧 chunk 并标记 READY")
    void vectorizeSuccess() {
        SourceFile file = file();
        given(sourceFileRepository.findById(fileId)).willReturn(Optional.of(file));
        given(embeddingClient.embedAll(anyList())).willReturn(List.of("[0.1,0.2]"));

        service.vectorize(fileId, boardId, ownerId, "hello world");

        verify(chunkRepository).deleteBySourceFileId(fileId);
        verify(chunkRepository).insertWithEmbedding(any(), eq(fileId), eq(boardId), eq(ownerId), eq(0),
                eq("hello world"), eq("[0.1,0.2]"));
        assertThat(file.getVectorStatus()).isEqualTo(VectorStatus.READY);
        assertThat(file.getVectorError()).isNull();
    }

    @Test
    @DisplayName("向量化失败：保留旧 chunk，记录 FAILED 与错误原因并抛出异常供 Stream 重试")
    void vectorizeFailureKeepsOldChunks() {
        SourceFile file = file();
        given(sourceFileRepository.findById(fileId)).willReturn(Optional.of(file));
        given(embeddingClient.embedAll(anyList())).willThrow(new IllegalStateException("embedding 调用失败：503"));

        assertThatThrownBy(() -> service.vectorize(fileId, boardId, ownerId, "hello world"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("503");

        verify(chunkRepository, never()).deleteBySourceFileId(any());
        verify(chunkRepository, never()).insertWithEmbedding(any(), any(), any(), any(), anyInt(), anyString(),
                anyString());
        assertThat(file.getVectorStatus()).isEqualTo(VectorStatus.FAILED);
        assertThat(file.getVectorError()).contains("503");
    }

    @Test
    @DisplayName("embedding 数量与 chunk 不一致同样按失败处理")
    void vectorizeCountMismatchFails() {
        SourceFile file = file();
        given(sourceFileRepository.findById(fileId)).willReturn(Optional.of(file));
        given(embeddingClient.embedAll(anyList())).willReturn(List.of());

        assertThatThrownBy(() -> service.vectorize(fileId, boardId, ownerId, "hello world"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("数量");
        assertThat(file.getVectorStatus()).isEqualTo(VectorStatus.FAILED);
    }

    @Test
    @DisplayName("检索按相似度 SQL 返回顺序回填实体，并传入相似度阈值")
    void searchPreservesRelevanceOrder() {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        DocumentChunk first = new DocumentChunk(fileId, boardId, ownerId, 0, "最相关");
        DocumentChunk second = new DocumentChunk(fileId, boardId, ownerId, 1, "次相关");
        ReflectionTestUtils.setField(first, "id", firstId);
        ReflectionTestUtils.setField(second, "id", secondId);
        given(embeddingClient.embed("问题")).willReturn("[1.0,0.0]");
        given(chunkRepository.searchIdsByVector(boardId, ownerId, "[1.0,0.0]", 0.25, 5))
                .willReturn(List.of(firstId, secondId));
        // findAllById 返回顺序与 SQL 无关（模拟 JPA 乱序）
        given(chunkRepository.findAllById(List.of(firstId, secondId)))
                .willReturn(List.of(second, first));

        List<DocumentChunk> results = service.search(boardId, ownerId, "问题", 5);

        assertThat(results).extracting(DocumentChunk::getContent).containsExactly("最相关", "次相关");
    }

    @Test
    @DisplayName("检索 embedding 失败时降级为空结果，不影响 Agent 继续处理")
    void searchDegradesOnEmbeddingFailure() {
        given(embeddingClient.embed(anyString())).willThrow(new IllegalStateException("down"));
        assertThat(service.search(boardId, ownerId, "问题", 5)).isEmpty();
        verify(chunkRepository, never()).searchIdsByVector(any(), any(), anyString(), anyDouble(), anyInt());
    }

    @Test
    @DisplayName("长文本按重叠切块，块数大于 1")
    void splitProducesOverlappingChunks() {
        String text = "a".repeat(2_000);
        @SuppressWarnings("unchecked")
        List<String> chunks = (List<String>) ReflectionTestUtils.invokeMethod(service, "split", text);
        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(0)).hasSize(800);
        assertThat(chunks.get(1).startsWith("a")).isTrue();
        assertThat(Collections.frequency(chunks, "")).isZero();
    }
}
