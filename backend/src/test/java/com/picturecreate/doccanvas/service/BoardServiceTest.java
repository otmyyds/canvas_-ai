package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;

@ExtendWith(MockitoExtension.class)
@DisplayName("画布锁与 revision 校验")
class BoardServiceTest {

    @Mock
    private BoardRepository boardRepository;
    @Mock
    private AssetRepository assetRepository;
    @Mock
    private ObjectStorageService objectStorageService;
    @Mock
    private BoardEditingGuard editingGuard;
    @Mock
    private BoardRevisionService revisionService;

    private BoardService service;

    private final UUID boardId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final CurrentUser user = new CurrentUser(ownerId, "alice@test.com", "Alice");

    @BeforeEach
    void setUp() {
        service = new BoardService(boardRepository, assetRepository, objectStorageService, editingGuard,
                revisionService);
    }

    private Board board(long revision) {
        Board board = new Board(ownerId, "原标题");
        ReflectionTestUtils.setField(board, "id", boardId);
        ReflectionTestUtils.setField(board, "revision", revision);
        return board;
    }

    @Test
    @DisplayName("assertRevision：缺少版本 400，版本不一致 409，一致通过")
    void assertRevision() {
        Board board = board(5L);
        assertThatCode(() -> service.assertRevision(board, 5L)).doesNotThrowAnyException();
        assertThatThrownBy(() -> service.assertRevision(board, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedRevision");
        assertThatThrownBy(() -> service.assertRevision(board, 4L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("画布内容已被更新");
    }

    @Test
    @DisplayName("lockForEdit：先校验编辑守卫，再校验 expectedRevision")
    void lockForEditChecksGuardBeforeRevision() {
        Board board = board(5L);
        given(boardRepository.findByIdAndOwnerIdForUpdate(boardId, ownerId)).willReturn(Optional.of(board));
        doThrow(new IllegalStateException("AI 任务执行中，画布暂不可编辑")).when(editingGuard).assertEditable(boardId);

        // 即使 expectedRevision 也不匹配，也应先报编辑守卫错误
        assertThatThrownBy(() -> service.lockForEdit(boardId, user, 1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("画布暂不可编辑");
    }

    @Test
    @DisplayName("lockForEdit：守卫通过后版本不一致返回冲突错误，版本一致返回锁定画布")
    void lockForEditRevisionMismatch() {
        Board board = board(5L);
        given(boardRepository.findByIdAndOwnerIdForUpdate(boardId, ownerId)).willReturn(Optional.of(board));

        assertThatThrownBy(() -> service.lockForEdit(boardId, user, 1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("画布内容已被更新");
        assertThat(service.lockForEdit(boardId, user, 5L)).isSameAs(board);
    }

    @Test
    @DisplayName("重命名只改元数据，不递增内容 revision")
    void renameDoesNotBumpRevision() {
        Board board = board(5L);
        given(boardRepository.findByIdAndOwnerIdForUpdate(boardId, ownerId)).willReturn(Optional.of(board));

        Board renamed = service.rename(boardId, user, "新标题");

        assertThat(renamed.getTitle()).isEqualTo("新标题");
        assertThat(renamed.getRevision()).isEqualTo(5L);
        verify(revisionService, never()).bump(any());
    }

    @Test
    @DisplayName("bumpRevision 委托原子自增服务")
    void bumpDelegatesToRevisionService() {
        Board board = board(5L);
        given(revisionService.bump(board)).willReturn(6L);
        assertThat(service.bumpRevision(board)).isEqualTo(6L);
    }
}
