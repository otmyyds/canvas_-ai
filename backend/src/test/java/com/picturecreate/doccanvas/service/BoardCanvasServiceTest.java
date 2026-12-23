package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasSaveRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasBindingRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasRevisionResponse;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("自由元素差量保存与乐观版本")
class BoardCanvasServiceTest {

    @Mock
    private BoardService boardService;
    @Mock
    private ShapeRepository shapeRepository;
    @Mock
    private BoardEdgeRepository edgeRepository;
    @Mock
    private AssetRepository assetRepository;
    @Mock
    private BoardCanvasElementRepository elementRepository;
    @Mock
    private BoardCanvasBindingRepository bindingRepository;
    @Mock
    private BoardEditingGuard editingGuard;

    private BoardCanvasService service;

    private final UUID boardId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final CurrentUser user = new CurrentUser(ownerId, "alice@test.com", "Alice");
    private Board board;

    @BeforeEach
    void setUp() {
        service = new BoardCanvasService(boardService, shapeRepository, edgeRepository, assetRepository,
                elementRepository, bindingRepository, editingGuard, new ObjectMapper());
        board = new Board(ownerId, "画布");
        ReflectionTestUtils.setField(board, "id", boardId);
        ReflectionTestUtils.setField(board, "revision", 5L);
        given(boardService.lockOwned(boardId, ownerId)).willReturn(board);
        given(boardService.bumpRevision(board)).willReturn(6L);
        given(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of());
        given(bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of());
    }

    private CanvasElementRequest element(String id, String json, Integer version) {
        return new CanvasElementRequest(id, "geo", json, 0.0, 0.0, 100.0, 60.0, null, version);
    }

    @Test
    @DisplayName("修改已有元素：版本一致时 touch 递增版本并 bump revision，不整批重建")
    void updatesExistingElementWithVersionCheck() {
        BoardCanvasElement existing = new BoardCanvasElement(boardId, "shape:a", "geo", "{\"v\":1}",
                0.0, 0.0, 100.0, 60.0, null);
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(existing));

        CanvasRevisionResponse response = service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:a", "{\"v\":2}", 1)), List.of()));

        verify(boardService).assertRevision(board, 5L);
        assertThat(existing.getVersion()).isEqualTo(2);
        assertThat(response.revision()).isEqualTo(6L);
        assertThat(response.elementVersions()).singleElement().satisfies(item -> {
            assertThat(item.elementId()).isEqualTo("shape:a");
            assertThat(item.version()).isEqualTo(2);
        });
        verify(elementRepository, never()).saveAll(any());
        verify(elementRepository, never()).deleteAll(any());
    }

    @Test
    @DisplayName("元素版本不一致返回 409 语义，不写入任何数据")
    void rejectsStaleElementVersion() {
        BoardCanvasElement existing = new BoardCanvasElement(boardId, "shape:a", "geo", "{\"v\":1}",
                0.0, 0.0, 100.0, 60.0, null);
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(existing));

        assertThatThrownBy(() -> service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:a", "{\"v\":2}", 2)), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已被其他保存修改");
        assertThat(existing.getVersion()).isEqualTo(1);
        verify(boardService, never()).bumpRevision(any());
    }

    @Test
    @DisplayName("已有元素缺少版本号返回参数错误")
    void rejectsMissingElementVersion() {
        BoardCanvasElement existing = new BoardCanvasElement(boardId, "shape:a", "geo", "{\"v\":1}",
                0.0, 0.0, 100.0, 60.0, null);
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(existing));

        assertThatThrownBy(() -> service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:a", "{\"v\":2}", null)), List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少自由元素版本号");
    }

    @Test
    @DisplayName("新元素插入、消失元素删除，并返回新元素版本号")
    void insertsNewAndDeletesMissingElements() {
        BoardCanvasElement old = new BoardCanvasElement(boardId, "shape:old", "geo", "{}",
                0.0, 0.0, 100.0, 60.0, null);
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(old));

        CanvasRevisionResponse response = service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:new", "{\"v\":1}", null)), List.of(new CanvasBindingRequest("b1", "arrow", "{}"))));

        ArgumentCaptor<List<BoardCanvasElement>> inserted = ArgumentCaptor.forClass(List.class);
        verify(elementRepository).saveAll(inserted.capture());
        assertThat(inserted.getValue()).extracting(BoardCanvasElement::getElementId).containsExactly("shape:new");
        ArgumentCaptor<Collection<BoardCanvasElement>> deleted = ArgumentCaptor.forClass(Collection.class);
        verify(elementRepository).deleteAll(deleted.capture());
        assertThat(deleted.getValue()).containsExactly(old);
        verify(bindingRepository).saveAll(any());
        assertThat(response.revision()).isEqualTo(6L);
        assertThat(response.elementVersions()).singleElement().satisfies(item -> {
            assertThat(item.elementId()).isEqualTo("shape:new");
            assertThat(item.version()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("内容未变化时不递增 revision，也不调用 bump")
    void unchangedSaveDoesNotBumpRevision() {
        BoardCanvasElement existing = new BoardCanvasElement(boardId, "shape:a", "geo", "{}",
                0.0, 0.0, 100.0, 60.0, null);
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(existing));

        CanvasRevisionResponse response = service.save(boardId, user,
                new BoardCanvasSaveRequest(5L, List.of(element("shape:a", "{}", 1)), List.of()));

        assertThat(response.revision()).isEqualTo(5L);
        assertThat(existing.getVersion()).isEqualTo(1);
        verify(boardService, never()).bumpRevision(any());
    }

    @Test
    @DisplayName("新元素携带旧版本号视为已被其他端删除")
    void rejectsRecreatedElementWithPositiveVersion() {
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of());
        assertThatThrownBy(() -> service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:a", "{}", 1)), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("自由元素已被删除");
    }

    @Test
    @DisplayName("自由元素 id 与结构化节点冲突时拒绝保存")
    void rejectsStructuredElementIdCollision() {
        Shape shape = new Shape(boardId, "节点", "rectangle", 0, 0, 0, 100, 60);
        UUID shapeId = UUID.randomUUID();
        ReflectionTestUtils.setField(shape, "id", shapeId);
        given(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(shape));

        assertThatThrownBy(() -> service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(element("shape:" + shapeId, "{}", null)), List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("冲突");
    }

    @Test
    @DisplayName("绑定变化也会触发更新与 revision 递增")
    void bindingUpdateTouchesExisting() {
        BoardCanvasBinding existing = new BoardCanvasBinding(boardId, "b1", "arrow", "{}");
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of());
        given(bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).willReturn(List.of(existing));

        CanvasRevisionResponse response = service.save(boardId, user, new BoardCanvasSaveRequest(5L,
                List.of(), List.of(new CanvasBindingRequest("b1", "arrow", "{\"v\":2}"))));

        assertThat(existing.getRecordJson()).isEqualTo("{\"v\":2}");
        assertThat(existing.getVersion()).isEqualTo(2);
        assertThat(response.revision()).isEqualTo(6L);
        verify(boardService).assertRevision(eq(board), eq(5L));
    }
}
