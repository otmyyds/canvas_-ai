package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.BoardCanvasSaveRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasBindingRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasElementRequest;
import com.picturecreate.doccanvas.api.dto.BoardCanvasDtos.CanvasRevisionResponse;
import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.AiTaskStatus;
import com.picturecreate.doccanvas.domain.AiTaskStep;
import com.picturecreate.doccanvas.domain.AiTaskType;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.domain.SourceFile;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.AiTaskRepository;
import com.picturecreate.doccanvas.repository.AiTaskStepRepository;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardCheckpointRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.repository.SourceFileRepository;
import com.picturecreate.doccanvas.repository.UserAccountRepository;
import com.picturecreate.doccanvas.service.ai.BoardAction;
import com.picturecreate.doccanvas.service.ai.ImageGenerationService;
import com.picturecreate.doccanvas.service.ai.agent.AgentExecutionContext;
import com.picturecreate.doccanvas.service.ai.agent.AgentResult;
import com.picturecreate.doccanvas.service.ai.agent.AgentRuntime;
import com.picturecreate.doccanvas.storage.ObjectStorageService;

/**
 * 事务边界集成测试。
 *
 * 只验证单元测试验不了的东西：一次业务动作里的多条写，要么全提交、要么全回滚。
 * 这些都是项目历史上真实踩过的坑——@Transactional 曾经挂在 protected 且只被类内自调用的方法上，
 * 代理压根不介入，注解一次都没生效：任务收尾时图形写了一半而任务已被标成 FAILED、
 * 清空画布删了三张表就中断导致残留元素在前端刷新后复活、先删对象再删记录导致死图。
 * 当前画布涉及五张表：shapes、board_edges、board_canvas_elements、board_canvas_bindings、assets，
 * 清空与检查点回滚必须同时覆盖五张表，布尔字段恢复必须按 Boolean 绑定。
 *
 * 依赖本机 Docker：起真实 PostgreSQL(pgvector) 与 Redis 容器（镜像与 infra/docker-compose.yml 一致）。
 * RustFS 与两处模型调用用 mock 替换——本测试断言的是数据库原子性，不是对象存储或模型的行为。
 */
@SpringBootTest
@Testcontainers
@DisplayName("AI 任务事务边界")
class AiTaskTransactionIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void pointToContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.redis.redisson.config", () -> """
                singleServerConfig:
                  address: "redis://%s:%d"
                  database: 0
                """.formatted(REDIS.getHost(), REDIS.getMappedPort(6379)));
        // 本测试验证事务边界：生成步骤统一走单 Agent 桩，不触发分支委派的真实模型调用
        registry.add("app.ai.agent.delegation-enabled", () -> "false");
    }

    /** 对象存储（RustFS）与两处模型调用：外部依赖，本测试不关心其行为 */
    @MockitoBean
    private ObjectStorageService objectStorageService;
    @MockitoBean
    private AgentRuntime agentRuntime;
    @MockitoBean
    private ImageGenerationService imageGenerationService;

    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private BoardRepository boardRepository;
    /** 用 spy 在第二条图形写入时注入失败，验证前面的写入会随事务一起回滚 */
    @MockitoSpyBean
    private ShapeRepository shapeRepository;
    /** 清空步骤删除连线时注入失败，验证前面已执行的删除一起回滚 */
    @MockitoSpyBean
    private BoardEdgeRepository edgeRepository;
    /** 检查点恢复插入自由元素时注入失败，验证回滚保画布并保留检查点 */
    @MockitoSpyBean
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private BoardCanvasElementRepository elementRepository;
    @Autowired
    private BoardCanvasBindingRepository bindingRepository;
    @Autowired
    private BoardCheckpointRepository checkpointRepository;
    @Autowired
    private AssetRepository assetRepository;
    @Autowired
    private SourceFileRepository sourceFileRepository;
    @Autowired
    private AiTaskRepository taskRepository;
    @Autowired
    private AiTaskStepRepository stepRepository;
    @Autowired
    private AiTaskService aiTaskService;
    @Autowired
    private AssetService assetService;
    @Autowired
    private FileService fileService;
    @Autowired
    private BoardCanvasService boardCanvasService;
    @Autowired
    private ShapeEditService shapeEditService;
    @Autowired
    private BoardLayoutService boardLayoutService;

    private UUID ownerId;
    private UUID boardId;

    /** 预置的五表画布数据，用于逐字段断言检查点恢复 */
    private record SeededBoard(Asset asset, Shape root, Shape child, BoardEdge edge,
            BoardCanvasElement element, BoardCanvasBinding binding) {
    }

    /** 每个用例一套独立的用户与画布，避免用例之间互相干扰（users.email 唯一，故加随机后缀） */
    @BeforeEach
    void createBoard() {
        UUID userId = userAccountRepository
                .save(new UserAccount(UUID.randomUUID() + "@transaction-test.local", "事务测试"))
                .getId();
        ownerId = userId;
        boardId = boardRepository.save(new Board(userId, "事务测试画布")).getId();
    }

    /** 创建一个 AGENT_PLAN 任务并写入指定类型的步骤（步骤序号从 1 开始） */
    private UUID savePlan(String goal, AiTaskType... stepTypes) {
        UUID taskId = taskRepository.save(new AiTask(boardId, ownerId, AiTaskType.AGENT_PLAN, goal)).getId();
        for (int index = 0; index < stepTypes.length; index++) {
            AiTaskType stepType = stepTypes[index];
            stepRepository.save(new AiTaskStep(taskId, index + 1, stepType,
                    stepType + " 步骤", "测试步骤", "按测试要求执行本步"));
        }
        return taskId;
    }

    /** 预置覆盖五张表的画布：折叠且手动尺寸的根节点、子节点、连线、资产、自由元素与绑定 */
    private SeededBoard seedFullBoard() {
        Asset asset = assetRepository.save(new Asset(ownerId, boardId, null, "doc-canvas",
                "users/%s/boards/%s/assets/%s.png".formatted(ownerId, boardId, UUID.randomUUID()),
                "image/png", 1024L, 1024, 1024));
        Shape root = new Shape(boardId, "节点A", "ellipse", 0, 10, 20, 200, 96);
        root.collapse(true);
        root.markManualSize(true);
        root.applyVisual("{\"color\":\"blue\",\"fill\":\"solid\"}");
        root = shapeRepository.save(root);
        Shape child = shapeRepository.save(new Shape(boardId, "节点B", "ellipse", 1, 300, 0, 200, 96));
        BoardEdge edge = edgeRepository.save(new BoardEdge(boardId, root.getId(), child.getId(), "上级"));
        BoardCanvasElement element = elementRepository.save(new BoardCanvasElement(boardId, "shape:free-1", "geo",
                "{\"id\":\"shape:free-1\",\"typeName\":\"shape\",\"type\":\"geo\",\"x\":40,\"y\":50}",
                40.0, 50.0, 120.0, 80.0, asset.getId()));
        BoardCanvasBinding binding = bindingRepository.save(new BoardCanvasBinding(boardId, "binding:free-1", "arrow",
                "{\"id\":\"binding:free-1\",\"typeName\":\"binding\",\"fromId\":\"shape:free-1\",\"toId\":\"shape:free-2\"}"));
        return new SeededBoard(asset, root, child, edge, element, binding);
    }

    /** 逐表逐字段断言五表画布被原样恢复 */
    private void assertFullBoardRestored(SeededBoard seed) {
        List<Shape> shapes = shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        assertThat(shapes).extracting(Shape::getId)
                .containsExactlyInAnyOrder(seed.root().getId(), seed.child().getId());
        Shape restoredRoot = shapes.stream()
                .filter(shape -> shape.getId().equals(seed.root().getId()))
                .findFirst().orElseThrow();
        assertThat(restoredRoot.getTitle()).isEqualTo("节点A");
        assertThat(restoredRoot.getLevel()).isEqualTo(0);
        assertThat(restoredRoot.getX()).isEqualTo(10.0);
        assertThat(restoredRoot.getY()).isEqualTo(20.0);
        assertThat(restoredRoot.getWidth()).isEqualTo(200.0);
        assertThat(restoredRoot.getHeight()).isEqualTo(96.0);
        assertThat(restoredRoot.getVisualJson()).isEqualTo("{\"color\":\"blue\",\"fill\":\"solid\"}");
        assertThat(restoredRoot.isCollapsed()).isTrue();
        assertThat(restoredRoot.isManualSize()).isTrue();

        List<BoardEdge> edges = edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId);
        assertThat(edges).extracting(BoardEdge::getId).containsExactly(seed.edge().getId());
        assertThat(edges.get(0).getFromShapeId()).isEqualTo(seed.root().getId());
        assertThat(edges.get(0).getToShapeId()).isEqualTo(seed.child().getId());
        assertThat(edges.get(0).getLabel()).isEqualTo("上级");

        List<BoardCanvasElement> elements = elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        assertThat(elements).hasSize(1);
        BoardCanvasElement restoredElement = elements.get(0);
        assertThat(restoredElement.getId()).isEqualTo(seed.element().getId());
        assertThat(restoredElement.getElementId()).isEqualTo("shape:free-1");
        assertThat(restoredElement.getElementType()).isEqualTo("geo");
        assertThat(restoredElement.getRecordJson()).isEqualTo(seed.element().getRecordJson());
        assertThat(restoredElement.getX()).isEqualTo(40.0);
        assertThat(restoredElement.getY()).isEqualTo(50.0);
        assertThat(restoredElement.getWidth()).isEqualTo(120.0);
        assertThat(restoredElement.getHeight()).isEqualTo(80.0);
        assertThat(restoredElement.getAssetId()).isEqualTo(seed.asset().getId());
        assertThat(restoredElement.getVersion()).isEqualTo(1);

        List<BoardCanvasBinding> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
        assertThat(bindings).hasSize(1);
        assertThat(bindings.get(0).getId()).isEqualTo(seed.binding().getId());
        assertThat(bindings.get(0).getBindingId()).isEqualTo("binding:free-1");
        assertThat(bindings.get(0).getBindingType()).isEqualTo("arrow");
        assertThat(bindings.get(0).getRecordJson()).isEqualTo(seed.binding().getRecordJson());
        assertThat(bindings.get(0).getVersion()).isEqualTo(1);

        List<Asset> assets = assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, ownerId);
        assertThat(assets).extracting(Asset::getId).containsExactly(seed.asset().getId());
        assertThat(assets.get(0).getStorageKey()).isEqualTo(seed.asset().getStorageKey());
    }

    @Test
    @DisplayName("清空画布失败：五张表一起回滚并按检查点原样恢复（含布尔字段与自由元素/绑定）")
    void clearCanvasFailureRestoresAllFiveTables() {
        SeededBoard seed = seedFullBoard();

        willThrow(new IllegalStateException("模拟连线删除失败"))
                .given(edgeRepository).deleteByBoardId(boardId);

        UUID taskId = savePlan("清空画布", AiTaskType.CLEAR_CANVAS);
        aiTaskService.executeTask(taskId);

        // 回滚后再按检查点恢复：五张表逐字段还原，布尔列必须按 Boolean 绑定，否则 PG 恢复必然失败
        assertFullBoardRestored(seed);
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(AiTaskStatus.FAILED);
        assertThat(task.getErrorMessage()).contains("模拟连线删除失败").doesNotContain("回退失败");
        // 恢复成功后检查点删除；恢复本身递增 revision，让前端感知内容已回退
        assertThat(checkpointRepository.findByTaskId(taskId)).isEmpty();
        assertThat(boardRepository.findById(boardId).orElseThrow().getRevision()).isEqualTo(1L);
    }

    @Test
    @DisplayName("清空画布成功：五张表全部清空并递增 revision，检查点删除")
    void clearCanvasSuccessDeletesAllFiveTables() {
        SeededBoard seed = seedFullBoard();

        UUID taskId = savePlan("清空画布", AiTaskType.CLEAR_CANVAS);
        aiTaskService.executeTask(taskId);

        assertThat(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).isEmpty();
        assertThat(edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId)).isEmpty();
        assertThat(elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).isEmpty();
        assertThat(bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).isEmpty();
        assertThat(assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, ownerId)).isEmpty();
        assertThat(seed.asset().getId()).isNotNull();
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(AiTaskStatus.SUCCEEDED);
        assertThat(checkpointRepository.findByTaskId(taskId)).isEmpty();
        assertThat(boardRepository.findById(boardId).orElseThrow().getRevision()).isEqualTo(1L);
    }

    @Test
    @DisplayName("第二步失败：回退非空画布五张表，清除已提交的第一步写入并删除检查点")
    void failedPlanRestoresNonEmptyBoardFromCheckpoint() {
        SeededBoard seed = seedFullBoard();
        given(agentRuntime.generate(any(AgentExecutionContext.class), any()))
                .willReturn(AgentResult.modified("第一步提案", List.of(
                        new BoardAction.CreateShape(null, "第一步新增节点", "ellipse", 0, 600, 400, 200, 96)),
                        null, "test-model", 1, 2, 100))
                .willThrow(new IllegalStateException("模拟第二步失败"));

        UUID taskId = savePlan("两步计划", AiTaskType.GENERATE_MINDMAP, AiTaskType.GENERATE_MINDMAP);
        aiTaskService.executeTask(taskId);

        // 第一步已经提交了新节点；回退必须把它删掉，同时原样恢复原有五表（含 collapsed/manual_size）
        assertFullBoardRestored(seed);
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(AiTaskStatus.FAILED);
        assertThat(task.getErrorMessage()).contains("模拟第二步失败").doesNotContain("回退失败");
        assertThat(checkpointRepository.findByTaskId(taskId)).isEmpty();
        // 第一步写入递增一次，检查点恢复再递增一次
        assertThat(boardRepository.findById(boardId).orElseThrow().getRevision()).isEqualTo(2L);
    }

    @Test
    @DisplayName("回退失败：保留检查点且画布五张表不被删改，任务记录回退失败原因")
    void restoreFailureKeepsCheckpointAndBoardIntact() {
        SeededBoard seed = seedFullBoard();
        given(agentRuntime.generate(any(AgentExecutionContext.class), any()))
                .willThrow(new IllegalStateException("模拟生成失败"));
        doAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql != null && sql.contains("board_canvas_elements")) {
                throw new IllegalStateException("模拟恢复插入失败");
            }
            return invocation.callRealMethod();
        }).when(jdbcTemplate).batchUpdate(anyString(), org.mockito.ArgumentMatchers.<List<Object[]>>any());

        UUID taskId = savePlan("回退失败计划", AiTaskType.GENERATE_MINDMAP);
        aiTaskService.executeTask(taskId);

        // 恢复事务整体回滚：五张表保持原样，唯一恢复依据（检查点）必须保留供人工/后续重试
        assertFullBoardRestored(seed);
        assertThat(checkpointRepository.findByTaskId(taskId)).isPresent();
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(AiTaskStatus.FAILED);
        assertThat(task.getErrorMessage()).contains("画布回退失败").contains("模拟恢复插入失败");
        assertThat(boardRepository.findById(boardId).orElseThrow().getRevision()).isZero();
    }

    @Test
    @DisplayName("任务收尾：应用动作中途失败时，已写入的图形一起回滚")
    void finishRollsBackPartiallyAppliedActions() {
        given(agentRuntime.generate(any(AgentExecutionContext.class), any()))
                .willReturn(AgentResult.modified("测试提案", List.of(
                        new BoardAction.CreateShape(null, "第一个节点", "ellipse", 0, 140, 140, 200, 96),
                        new BoardAction.CreateShape(null, "第二个节点", "ellipse", 0, 340, 140, 200, 96)),
                        null, "test-model", 1, 2, 100));
        // 第二条图形写入时抛错：第一条已写入的图形必须随事务一起回滚
        // 必须用 doAnswer 打桩：given(spy).save(any()) 会先真实调用一次 save(null)
        AtomicInteger saves = new AtomicInteger();
        doAnswer(invocation -> {
            if (saves.incrementAndGet() == 2) {
                throw new IllegalStateException("模拟第二条图形写入失败");
            }
            return invocation.callRealMethod();
        }).when(shapeRepository).save(any(Shape.class));

        UUID taskId = savePlan("画一张思维导图", AiTaskType.GENERATE_MINDMAP);
        aiTaskService.executeTask(taskId);

        // 第一个节点不能留下来：否则任务显示失败，画布上却多了半套结构且无法回收
        assertThat(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).isEmpty();
        assertThat(taskRepository.findById(taskId).orElseThrow().getStatus()).isEqualTo(AiTaskStatus.FAILED);
    }

    @Test
    @DisplayName("自由元素保存：expectedRevision 与逐元素版本校验，冲突拒绝且版本递增")
    void canvasSaveEnforcesExpectedRevisionAndElementVersion() {
        String elementJson = "{\"id\":\"shape:free-1\",\"typeName\":\"shape\",\"type\":\"geo\"}";
        CanvasRevisionResponse created = boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                0L,
                List.of(new CanvasElementRequest("shape:free-1", "geo", elementJson, 10.0, 20.0, 100.0, 60.0, null,
                        null)),
                List.of(new CanvasBindingRequest("binding:free-1", "arrow",
                        "{\"id\":\"binding:free-1\",\"fromId\":\"shape:free-1\"}"))));
        assertThat(created.revision()).isEqualTo(1L);
        assertThat(created.elementVersions()).hasSize(1);
        assertThat(created.elementVersions().get(0).elementId()).isEqualTo("shape:free-1");
        assertThat(created.elementVersions().get(0).version()).isEqualTo(1);

        var loaded = boardCanvasService.load(boardId, currentUser());
        assertThat(loaded.revision()).isEqualTo(1L);
        assertThat(loaded.elements()).hasSize(1);
        assertThat(loaded.elements().get(0).elementId()).isEqualTo("shape:free-1");
        assertThat(loaded.elements().get(0).version()).isEqualTo(1);
        assertThat(loaded.bindings()).hasSize(1);
        assertThat(loaded.bindings().get(0).bindingId()).isEqualTo("binding:free-1");

        // 过期 expectedRevision 返回冲突
        assertThatThrownBy(() -> boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                0L, List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("请刷新");
        // 缺少 expectedRevision 属于参数错误
        assertThatThrownBy(() -> boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                null, List.of(), List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedRevision");

        String updatedJson = "{\"id\":\"shape:free-1\",\"typeName\":\"shape\",\"type\":\"geo\",\"x\":99}";
        CanvasRevisionResponse updated = boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                1L,
                List.of(new CanvasElementRequest("shape:free-1", "geo", updatedJson, 99.0, 20.0, 100.0, 60.0, null,
                        1)),
                List.of()));
        assertThat(updated.revision()).isEqualTo(2L);
        assertThat(updated.elementVersions().get(0).version()).isEqualTo(2);

        // 逐元素版本落后同样拒绝，版本缺失属于参数错误
        assertThatThrownBy(() -> boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                2L,
                List.of(new CanvasElementRequest("shape:free-1", "geo", updatedJson, 120.0, 20.0, 100.0, 60.0, null,
                        1)),
                List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("其他保存修改");
        assertThatThrownBy(() -> boardCanvasService.save(boardId, currentUser(), new BoardCanvasSaveRequest(
                2L,
                List.of(new CanvasElementRequest("shape:free-1", "geo", updatedJson, 120.0, 20.0, 100.0, 60.0, null,
                        null)),
                List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("版本号");
    }

    @Test
    @DisplayName("结构写入口：新建/删除/排序/布局在过期 expectedRevision 下全部返回 409")
    void structuralWritersRejectStaleExpectedRevision() {
        long initial = boardRepository.findById(boardId).orElseThrow().getRevision();
        var created = shapeEditService.createNode(boardId, currentUser(), initial, null, "根节点");
        UUID shapeId = created.created().getId();
        long afterCreate = created.revision();
        assertThat(afterCreate).isEqualTo(initial + 1);

        assertThatThrownBy(() -> shapeEditService.createNode(boardId, currentUser(), initial, null, "过期新建"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> shapeEditService.reorderChildren(boardId, currentUser(), initial, null, List.of()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> shapeEditService.delete(boardId, currentUser(), initial, shapeId))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> boardLayoutService.applyLayout(boardId, currentUser(), initial))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> boardLayoutService.updateLayoutStyle(boardId, currentUser(), initial, "LOGIC"))
                .isInstanceOf(IllegalStateException.class);

        // 用最新 revision 删除后，旧 revision 被后续布局拒绝
        var deleted = shapeEditService.delete(boardId, currentUser(), afterCreate, shapeId);
        assertThat(deleted.revision()).isEqualTo(afterCreate + 1);
        assertThatThrownBy(() -> boardLayoutService.applyLayout(boardId, currentUser(), afterCreate))
                .isInstanceOf(IllegalStateException.class);
        var layout = boardLayoutService.applyLayout(boardId, currentUser(), deleted.revision());
        assertThat(layout.revision()).isGreaterThan(deleted.revision());
    }

    @Test
    @DisplayName("删除资产：记录先落库删掉，对象存储清理失败不回滚也不抛异常")
    void deleteAllKeepsRecordsDeletedWhenStoragePurgeFails() {
        Asset asset = saveAsset();
        willThrow(new IllegalStateException("模拟对象存储删除失败"))
                .given(objectStorageService).delete(asset.getStorageKey());

        assertThatCode(() -> assetService.deleteAll(boardId, ownerId)).doesNotThrowAnyException();

        // 记录已删，不会留下指向不存在对象的死图；对象删不掉只留一个孤儿对象
        assertThat(assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, ownerId)).isEmpty();
    }

    @Test
    @DisplayName("删除资产：记录提交后才去清对象存储")
    void deleteAllPurgesStorageAfterCommit() {
        Asset asset = saveAsset();

        assetService.deleteAll(boardId, ownerId);

        verify(objectStorageService).delete(asset.getStorageKey());
        assertThat(assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, ownerId)).isEmpty();
    }

    private Asset saveAsset() {
        return assetRepository.save(new Asset(ownerId, boardId, null, "doc-canvas",
                "users/%s/boards/%s/assets/%s.png".formatted(ownerId, boardId, UUID.randomUUID()),
                "image/png", 1024L, 1024, 1024));
    }

    @Test
    @DisplayName("思维导图 plan 连成环时任务照样成功：不再爆栈让消费线程静默死掉")
    void cyclicMindmapPlanStillSucceeds() {
        given(agentRuntime.generate(any(AgentExecutionContext.class), any()))
                .willReturn(AgentResult.modified("测试提案", List.of(
                        new BoardAction.CreateShape("n1", "节点A", "ellipse", 1, 0, 0, 200, 96),
                        new BoardAction.CreateShape("n2", "节点B", "ellipse", 1, 0, 0, 200, 96),
                        new BoardAction.Connect("n1", "n2", null, null, null, null),
                        new BoardAction.Connect("n2", "n1", null, null, null, null)),
                        null, "test-model", 1, 2, 100));

        UUID taskId = savePlan("画一张思维导图", AiTaskType.GENERATE_MINDMAP);
        aiTaskService.executeTask(taskId);

        assertThat(taskRepository.findById(taskId).orElseThrow().getStatus()).isEqualTo(AiTaskStatus.SUCCEEDED);
        assertThat(shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId)).hasSize(2);
    }

    @Test
    @DisplayName("删除资料：对象存储清理失败不回滚也不抛异常，记录保持已删除")
    void deleteFileKeepsRecordDeletedWhenStoragePurgeFails() {
        SourceFile file = saveSourceFile();
        willThrow(new IllegalStateException("模拟对象存储删除失败"))
                .given(objectStorageService).delete(file.getStorageKey());

        assertThatCode(() -> fileService.delete(file.getId(), currentUser())).doesNotThrowAnyException();

        // 曾经是先删对象再删记录：记录删除失败回滚后，对象已没了，前端就是一条 404 死链
        assertThat(sourceFileRepository.findById(file.getId())).isEmpty();
    }

    @Test
    @DisplayName("删除资料：记录提交后才去清对象存储")
    void deleteFilePurgesStorageAfterCommit() {
        SourceFile file = saveSourceFile();

        fileService.delete(file.getId(), currentUser());

        verify(objectStorageService).delete(file.getStorageKey());
        assertThat(sourceFileRepository.findById(file.getId())).isEmpty();
    }

    private CurrentUser currentUser() {
        return new CurrentUser(ownerId, "transaction-test@local", "事务测试");
    }

    private SourceFile saveSourceFile() {
        return sourceFileRepository.save(new SourceFile(boardId, ownerId,
                "users/%s/boards/%s/source-files/%s/notes.md".formatted(ownerId, boardId, UUID.randomUUID()),
                "notes.md", "text/markdown", 512L));
    }
}
