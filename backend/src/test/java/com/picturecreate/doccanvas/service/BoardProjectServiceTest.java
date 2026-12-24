package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectExportRequest;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectFile;
import com.picturecreate.doccanvas.api.dto.ProjectDtos.ProjectImportResponse;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.storage.ObjectStorageService;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObject;
import com.picturecreate.doccanvas.storage.ObjectStorageService.StoredObjectContent;

@ExtendWith(MockitoExtension.class)
@DisplayName("项目 JSON 导出序号化与 null 字段省略")
class BoardProjectServiceTest {

    @Mock
    private BoardRepository boardRepository;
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
    private ObjectStorageService objectStorageService;
    @Mock
    private BoardEditingGuard editingGuard;
    @Mock
    private BoardRevisionService revisionService;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private BoardProjectService service;
    private CurrentUser user;

    @BeforeEach
    void setUp() {
        service = new BoardProjectService(boardRepository, shapeRepository, edgeRepository, assetRepository,
                elementRepository, bindingRepository, objectStorageService, editingGuard, objectMapper,
                revisionService);
        ReflectionTestUtils.setField(service, "appVersion", "test");
        ReflectionTestUtils.setField(service, "projectMaxImages", 10);
        ReflectionTestUtils.setField(service, "projectMaxBytes", 80L * 1024 * 1024);
        ReflectionTestUtils.setField(service, "projectMaxImageBytes", 5L * 1024 * 1024);
        user = new CurrentUser(UUID.randomUUID(), "test@example.com", "tester");
    }

    @Test
    @DisplayName("导出只写序号且省略 null 字段，原画布删除后仍能完整导入为新画布")
    void exportUsesSequentialIdsAndImportsAfterSourceDeleted() throws Exception {
        UUID sourceBoardId = UUID.randomUUID();
        Board sourceBoard = new Board(user.id(), "我的画布");
        setId(sourceBoard, sourceBoardId);
        sourceBoard.rememberRadialLayout(null);

        Shape s1 = new Shape(sourceBoardId, "根节点", "rect", 0, 0, 0, 200, 60);
        Shape s2 = new Shape(sourceBoardId, "子节点A", "rect", 1, 300, -80, 160, 50);
        Shape s3 = new Shape(sourceBoardId, "子节点B", "rect", 1, 300, 80, 160, 50);
        setId(s1, UUID.randomUUID());
        setId(s2, UUID.randomUUID());
        setId(s3, UUID.randomUUID());

        // e1 的 label/style/color/side 全部为 null，e2 有 side=RIGHT 验证非 null 字段仍保留
        BoardEdge e1 = new BoardEdge(sourceBoardId, s1.getId(), s2.getId(), null, null, null, 2);
        e1.reorder(0, null);
        BoardEdge e2 = new BoardEdge(sourceBoardId, s1.getId(), s3.getId(), "标签", "straight", null, 2);
        e2.reorder(1, "RIGHT");
        setId(e1, UUID.randomUUID());
        setId(e2, UUID.randomUUID());

        // 自由箭头 parentId 挂在结构化根节点 s1 下，绑定 fromId=箭头 toId=s2；再加一张图片
        String arrowRecordId = "shape:" + UUID.randomUUID();
        String arrowJson = "{\"typeName\":\"shape\",\"id\":\"" + arrowRecordId
                + "\",\"type\":\"arrow\",\"x\":10,\"y\":10,\"parentId\":\"shape:" + s1.getId()
                + "\",\"props\":{\"w\":50,\"h\":10},\"meta\":{}}";
        BoardCanvasElement arrowEl = new BoardCanvasElement(sourceBoardId, arrowRecordId, "arrow",
                arrowJson, 10.0, 10.0, 50.0, 10.0, null);

        UUID assetId = UUID.randomUUID();
        String imgRecordId = "shape:" + UUID.randomUUID();
        String imgJson = "{\"typeName\":\"shape\",\"id\":\"" + imgRecordId
                + "\",\"type\":\"image\",\"x\":50,\"y\":120,\"parentId\":\"page:page\",\"props\":{\"assetId\":\"asset:"
                + assetId + "\",\"url\":\"asset://" + assetId + "\",\"w\":100,\"h\":80},\"meta\":{}}";
        BoardCanvasElement imgEl = new BoardCanvasElement(sourceBoardId, imgRecordId, "image",
                imgJson, 50.0, 120.0, 100.0, 80.0, assetId);

        String bindingRecordId = "binding:" + UUID.randomUUID();
        String bindingJson = "{\"typeName\":\"binding\",\"id\":\"" + bindingRecordId
                + "\",\"type\":\"arrow\",\"fromId\":\"" + arrowRecordId + "\",\"toId\":\"shape:" + s2.getId()
                + "\",\"props\":{},\"meta\":{}}";
        BoardCanvasBinding binding = new BoardCanvasBinding(sourceBoardId, bindingRecordId, "arrow", bindingJson);

        Asset asset = new Asset(user.id(), sourceBoardId, null, "bucket", "images/old.png", "image/png", 100, 100, 80);
        setId(asset, assetId);
        byte[] pngBytes = tinyPng();

        sourceBoard.rememberRadialLayout("{\"version\":1,\"nodes\":[{\"id\":\"" + s1.getId() + "\"}]}");

        given(boardRepository.findByIdAndOwnerIdForUpdate(sourceBoardId, user.id()))
                .willReturn(Optional.of(sourceBoard));
        given(shapeRepository.findByBoardIdOrderByCreatedAtAsc(sourceBoardId)).willReturn(List.of(s1, s2, s3));
        given(edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(sourceBoardId)).willReturn(List.of(e1, e2));
        given(elementRepository.findByBoardIdOrderByCreatedAtAsc(sourceBoardId)).willReturn(List.of(arrowEl, imgEl));
        given(bindingRepository.findByBoardIdOrderByCreatedAtAsc(sourceBoardId)).willReturn(List.of(binding));
        given(assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(sourceBoardId, user.id()))
                .willReturn(List.of(asset));
        given(objectStorageService.get(asset.getStorageKey()))
                .willReturn(new StoredObjectContent("image/png", pngBytes));

        ProjectFile exported = service.export(sourceBoardId, user, new ProjectExportRequest(null, null));
        String json = objectMapper.writeValueAsString(exported);

        // 1. 全部改为纯序号字符串（1..3 节点，4..5 连线，6 资产），sourceBoardId 脱敏为 "0"
        assertThat(exported.sourceBoardId()).isEqualTo("0");
        assertThat(exported.graph().shapes()).extracting(s -> s.id()).containsExactly("1", "2", "3");
        assertThat(exported.graph().edges()).extracting(e -> e.id()).containsExactly("4", "5");
        assertThat(exported.graph().edges()).extracting(e -> e.fromShapeId()).containsExactly("1", "1");
        assertThat(exported.graph().edges()).extracting(e -> e.toShapeId()).containsExactly("2", "3");
        assertThat(exported.assets()).extracting(a -> a.id()).containsExactly("6");

        // 2. 整个 JSON 字符串中不出现任何真实 UUID
        assertThat(json).doesNotContain(sourceBoardId.toString(), s1.getId().toString(), s2.getId().toString(),
                s3.getId().toString(), e1.getId().toString(), e2.getId().toString(), assetId.toString(),
                arrowRecordId, imgRecordId, bindingRecordId);

        // 3. null 字段省略，非 null 值保留
        assertThat(json).doesNotContain("\"label\":null", "\"style\":null", "\"color\":null", "\"side\":null");
        assertThat(json).contains("\"side\":\"RIGHT\"", "\"label\":\"标签\"");

        // 4. 模拟原画布已删除：mock 导入时分配全新的 UUID，直接走 importAsNew 全链路
        given(boardRepository.existsByOwnerIdAndTitle(any(), anyString())).willReturn(false);
        given(boardRepository.save(any(Board.class))).willAnswer(invocation -> {
            Board b = invocation.getArgument(0);
            if (b.getId() == null) {
                setId(b, UUID.randomUUID());
            }
            return b;
        });
        given(shapeRepository.saveAll(anyList())).willAnswer(invocation -> assignIds(invocation.getArgument(0)));
        given(edgeRepository.saveAll(anyList())).willAnswer(invocation -> assignIds(invocation.getArgument(0)));
        given(assetRepository.saveAll(anyList())).willAnswer(invocation -> assignIds(invocation.getArgument(0)));
        given(objectStorageService.put(anyString(), anyString(), anyLong(), any()))
                .willAnswer(invocation -> new StoredObject("bucket", invocation.getArgument(0), "image/png",
                        invocation.getArgument(2, Long.class)));

        byte[] fileBytes = json.getBytes(StandardCharsets.UTF_8);
        ProjectImportResponse response = service.importAsNew(user, fileBytes, null);

        assertThat(response.boardId()).isNotNull().isNotEqualTo(sourceBoardId);
        verify(elementRepository).saveAll(org.mockito.ArgumentMatchers.<List<BoardCanvasElement>>any());
        verify(bindingRepository).saveAll(org.mockito.ArgumentMatchers.<List<BoardCanvasBinding>>any());

        // 捕获落库的节点与自由元素，校验 parentId / fromId / toId / 图片 assetId 全部映射到新 UUID
        ArgumentCaptor<List<Shape>> shapeCaptor = ArgumentCaptor.forClass(List.class);
        verify(shapeRepository).saveAll(shapeCaptor.capture());
        List<Shape> savedShapes = shapeCaptor.getValue();
        assertThat(savedShapes).hasSize(3);
        for (Shape s : savedShapes) {
            assertThat(s.getId()).isNotNull().isNotIn(s1.getId(), s2.getId(), s3.getId());
        }

        ArgumentCaptor<List<BoardCanvasElement>> elCaptor = ArgumentCaptor.forClass(List.class);
        verify(elementRepository).saveAll(elCaptor.capture());
        List<BoardCanvasElement> savedElements = elCaptor.getValue();
        assertThat(savedElements).hasSize(2);
        for (BoardCanvasElement el : savedElements) {
            assertThat(el.getRecordJson()).doesNotContain(s1.getId().toString(), s2.getId().toString(),
                    assetId.toString());
            if ("arrow".equals(el.getElementType())) {
                JsonNode node = objectMapper.readTree(el.getRecordJson());
                assertThat(node.path("parentId").asText())
                        .isEqualTo("shape:" + savedShapes.get(0).getId().toString());
            } else {
                JsonNode node = objectMapper.readTree(el.getRecordJson());
                String newAssetRef = node.path("props").path("assetId").asText();
                assertThat(newAssetRef).startsWith("asset:").isNotEqualTo("asset:" + assetId);
                assertThat(newAssetRef.substring("asset:".length()))
                        .isEqualTo(el.getAssetId().toString());
            }
        }

        ArgumentCaptor<List<BoardCanvasBinding>> bindingCaptor = ArgumentCaptor.forClass(List.class);
        verify(bindingRepository).saveAll(bindingCaptor.capture());
        BoardCanvasBinding savedBinding = bindingCaptor.getValue().get(0);
        assertThat(savedBinding.getRecordJson()).doesNotContain(arrowRecordId, s2.getId().toString());
        assertThat(savedBinding.getRecordJson()).contains("shape:" + savedShapes.get(1).getId().toString());

        // 树形图排列记忆里的节点 id 也已替换为新节点真实 id
        ArgumentCaptor<Board> boardCaptor = ArgumentCaptor.forClass(Board.class);
        verify(boardRepository, org.mockito.Mockito.times(2)).save(boardCaptor.capture());
        Board lastSavedBoard = boardCaptor.getValue();
        assertThat(lastSavedBoard.getRadialLayoutJson()).isNotNull()
                .contains(savedShapes.get(0).getId().toString())
                .doesNotContain(s1.getId().toString());
    }

    @Test
    @DisplayName("兼容导入此前带 UUID 字符串的旧格式文件")
    void legacyUuidIdsStillImportable() throws Exception {
        String json = "{\"format\":\"doc-canvas-project\",\"version\":1,\"sourceBoardId\":\""
                + UUID.randomUUID() + "\",\"sourceRevision\":1,\"exportedAt\":\"2026-12-24T00:00:00Z\","
                + "\"board\":{\"title\":\"旧文件\",\"layoutStyle\":\"RADIAL\",\"radialLayoutJson\":null,\"camera\":null},"
                + "\"graph\":{\"shapes\":[{\"id\":\"" + UUID.randomUUID()
                + "\",\"title\":\"A\",\"shape\":\"rect\",\"level\":0,\"x\":0,\"y\":0,\"width\":100,\"height\":50,"
                + "\"collapsed\":false,\"manualSize\":false}],\"edges\":[]},\"canvas\":{\"records\":[]},\"assets\":[]}";

        given(boardRepository.existsByOwnerIdAndTitle(any(), anyString())).willReturn(false);
        given(boardRepository.save(any(Board.class))).willAnswer(invocation -> {
            Board b = invocation.getArgument(0);
            setId(b, UUID.randomUUID());
            return b;
        });
        given(shapeRepository.saveAll(anyList())).willAnswer(invocation -> assignIds(invocation.getArgument(0)));

        ProjectImportResponse response = service.importAsNew(user,
                json.getBytes(StandardCharsets.UTF_8), null);
        assertThat(response.boardId()).isNotNull();
    }

    private static byte[] tinyPng() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static void setId(Object entity, UUID id) {
        ReflectionTestUtils.setField(entity, "id", id);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> List<T> assignIds(List<T> list) {
        List<T> result = new ArrayList<>();
        for (T item : list) {
            setId(item, UUID.randomUUID());
            result.add(item);
        }
        return result;
    }
}
