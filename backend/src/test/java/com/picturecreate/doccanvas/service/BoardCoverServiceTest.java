package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.picturecreate.doccanvas.common.ImageDecoderTest;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObject;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectSummary;
import com.picturecreate.doccanvas.support.NoopTransactionManager;

@ExtendWith(MockitoExtension.class)
@DisplayName("画布封面生命周期")
class BoardCoverServiceTest {

    @Mock
    private BoardService boardService;
    @Mock
    private BoardRepository boardRepository;
    @Mock
    private ObjectStorageService objectStorageService;
    @Mock
    private BoardEditingGuard editingGuard;

    private BoardCoverService service;

    private final UUID boardId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final CurrentUser user = new CurrentUser(ownerId, "alice@test.com", "Alice");

    @BeforeEach
    void setUp() {
        service = new BoardCoverService(boardService, boardRepository, objectStorageService, editingGuard,
                new TransactionTemplate(new NoopTransactionManager()));
    }

    private Board boardWithCover(String coverKey) {
        Board board = new Board(ownerId, "画布");
        ReflectionTestUtils.setField(board, "id", boardId);
        ReflectionTestUtils.setField(board, "coverKey", coverKey);
        ReflectionTestUtils.setField(board, "coverVersion", 1);
        return board;
    }

    @Test
    @DisplayName("更新封面：事务外上传，短事务换 key，提交后只删除 previous key")
    void updateCoverDeletesOnlyPreviousKey() throws IOException {
        Board board = boardWithCover("covers/" + boardId + "/old.png");
        given(boardService.getOwned(boardId, user)).willReturn(board);
        given(boardService.lockOwned(boardId, ownerId)).willReturn(board);
        given(objectStorageService.put(anyString(), eq("image/png"), anyLong(), any(InputStream.class)))
                .willAnswer(invocation -> new StoredObject("bucket", invocation.getArgument(0), "image/png",
                        invocation.getArgument(2, Long.class)));
        byte[] png = ImageDecoderTest.png(16, 10);

        service.updateCover(boardId, user, new MockMultipartFile("file", "cover.png", "image/png", png));

        assertThat(board.getCoverKey()).startsWith("covers/" + boardId + "/");
        assertThat(board.getCoverVersion()).isEqualTo(2);
        verify(objectStorageService).delete("covers/" + boardId + "/old.png");
        verify(objectStorageService, never()).deletePrefixExcept(anyString(), anyString(), any());
        verify(objectStorageService, never()).deletePrefixExcept(anyString(), anyString());
        verify(editingGuard).assertEditable(boardId);
    }

    @Test
    @DisplayName("更新封面事务失败时回滚字段并尽力删除刚上传的对象")
    void updateCoverCleansUploadedObjectOnFailure() throws IOException {
        Board board = boardWithCover("covers/" + boardId + "/old.png");
        given(boardService.getOwned(boardId, user)).willReturn(board);
        given(boardService.lockOwned(boardId, ownerId)).willThrow(new IllegalStateException("画布删除竞态"));
        given(objectStorageService.put(anyString(), eq("image/png"), anyLong(), any(InputStream.class)))
                .willAnswer(invocation -> new StoredObject("bucket", invocation.getArgument(0), "image/png",
                        invocation.getArgument(2, Long.class)));
        byte[] png = ImageDecoderTest.png(16, 10);

        assertThatThrownBy(() -> service.updateCover(boardId, user,
                new MockMultipartFile("file", "cover.png", "image/png", png)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("画布删除竞态");

        // 失败时删除的是刚上传的新对象，旧封面引用保持不变
        org.mockito.ArgumentCaptor<String> deleted = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(objectStorageService).delete(deleted.capture());
        assertThat(deleted.getValue()).startsWith("covers/" + boardId + "/")
                .isNotEqualTo("covers/" + boardId + "/old.png");
        assertThat(board.getCoverKey()).isEqualTo("covers/" + boardId + "/old.png");
        assertThat(board.getCoverVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("超过 1MB 或格式不符的封面在解码前被拒绝")
    void updateCoverRejectsInvalidFile() {
        given(boardService.getOwned(boardId, user)).willReturn(boardWithCover(null));
        assertThatThrownBy(() -> service.updateCover(boardId, user,
                new MockMultipartFile("file", "cover.gif", "image/gif", new byte[] { 1, 2, 3 })))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PNG 或 JPEG");
        byte[] oversize = new byte[1024 * 1024 + 1];
        assertThatThrownBy(() -> service.updateCover(boardId, user,
                new MockMultipartFile("file", "cover.png", "image/png", oversize)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1MB");
    }

    @Test
    @DisplayName("删除封面清空字段并删除旧文件")
    void deleteCoverRemovesFile() {
        Board board = boardWithCover("covers/" + boardId + "/old.png");
        given(boardService.lockOwned(boardId, ownerId)).willReturn(board);

        service.deleteCover(boardId, user);

        assertThat(board.getCoverKey()).isNull();
        assertThat(board.getCoverVersion()).isEqualTo(2);
        verify(objectStorageService).delete("covers/" + boardId + "/old.png");
    }

    @Test
    @DisplayName("孤儿清理只删除未被引用且超过 1 小时的对象")
    void cleanupOrphansOnlyDeletesOldUnreferenced() {
        Instant now = Instant.now();
        String keep = "covers/" + boardId + "/keep.png";
        String oldOrphan = "covers/" + boardId + "/orphan-old.png";
        String freshOrphan = "covers/" + boardId + "/orphan-fresh.png";
        String unknownTime = "covers/" + boardId + "/unknown.png";
        given(boardRepository.findAllCoverKeys()).willReturn(List.of(keep));
        given(objectStorageService.list("covers/")).willReturn(List.of(
                new StoredObjectSummary(keep, now.minusSeconds(7200)),
                new StoredObjectSummary(oldOrphan, now.minusSeconds(7200)),
                new StoredObjectSummary(freshOrphan, now.minusSeconds(60)),
                new StoredObjectSummary(unknownTime, null)));

        int removed = service.cleanupOrphans(now.minusSeconds(3600));

        assertThat(removed).isEqualTo(1);
        verify(objectStorageService).delete(oldOrphan);
        verify(objectStorageService, never()).delete(keep);
        verify(objectStorageService, never()).delete(freshOrphan);
        verify(objectStorageService, never()).delete(unknownTime);
    }
}
