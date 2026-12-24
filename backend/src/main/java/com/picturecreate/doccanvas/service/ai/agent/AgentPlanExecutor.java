package com.picturecreate.doccanvas.service.ai.agent;

import org.springframework.context.annotation.Profile;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.picturecreate.doccanvas.api.dto.TaskEvent;
import com.picturecreate.doccanvas.config.AppProperties;
import com.picturecreate.doccanvas.domain.AgentRole;
import com.picturecreate.doccanvas.domain.AgentRun;
import com.picturecreate.doccanvas.domain.AgentRunStatus;
import com.picturecreate.doccanvas.domain.AgentStepType;
import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.AiTaskStatus;
import com.picturecreate.doccanvas.domain.AiTaskStep;
import com.picturecreate.doccanvas.domain.AiTaskStepStatus;
import com.picturecreate.doccanvas.domain.AiTaskType;
import com.picturecreate.doccanvas.domain.Asset;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.BoardCanvasBinding;
import com.picturecreate.doccanvas.domain.BoardCanvasElement;
import com.picturecreate.doccanvas.domain.BoardEdge;
import com.picturecreate.doccanvas.domain.Shape;
import com.picturecreate.doccanvas.repository.AiTaskRepository;
import com.picturecreate.doccanvas.repository.AiTaskStepRepository;
import com.picturecreate.doccanvas.repository.AssetRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasBindingRepository;
import com.picturecreate.doccanvas.repository.BoardCanvasElementRepository;
import com.picturecreate.doccanvas.repository.BoardEdgeRepository;
import com.picturecreate.doccanvas.repository.ShapeRepository;
import com.picturecreate.doccanvas.service.AiTaskCancellation;
import com.picturecreate.doccanvas.service.AssetService;
import com.picturecreate.doccanvas.service.BoardCheckpointService;
import com.picturecreate.doccanvas.service.BoardRevisionService;
import com.picturecreate.doccanvas.service.BoardService;
import com.picturecreate.doccanvas.service.CurrentUser;
import com.picturecreate.doccanvas.service.TaskEventPublisher;
import com.picturecreate.doccanvas.service.ai.ApplyReport;
import com.picturecreate.doccanvas.service.ai.BoardAction;
import com.picturecreate.doccanvas.service.ai.BoardActionApplier;
import com.picturecreate.doccanvas.service.ai.BoardActionValidator;
import com.picturecreate.doccanvas.service.ai.ImageGenerationService;
import com.picturecreate.doccanvas.service.ai.SkillDefinition;
import com.picturecreate.doccanvas.service.ai.SkillLoader;
import com.picturecreate.doccanvas.service.ai.llm.TaskAbortedException;
import com.picturecreate.doccanvas.service.ai.llm.TaskRuntime;

/**
 * 计划执行器：按 seq 顺序逐步执行，每一步结束后检查真实画布状态。
 *
 * 整个计划共用一个 TaskRuntime（预算与截止时间），每一步单独一条 AgentRun，
 * 模型调用与工具调用轨迹按步骤归档。任一步失败或任务被中断时：
 * 1. 按计划开始前的检查点恢复画布；
 * 2. 当前步骤落 FAILED/ABORTED，后续步骤落 SKIPPED；
 * 3. 任务落 FAILED/ABORTED，最后才推送事件。
 */
@Profile("!lite")
@Component
public class AgentPlanExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentPlanExecutor.class);
    /** 保护并行分支同时向同一任务步骤追加 workLogs 时的读-改-写原子性 */
    private final Object workLogLock = new Object();

    private final AiTaskRepository taskRepository;
    private final AiTaskStepRepository stepRepository;
    private final ShapeRepository shapeRepository;
    private final BoardEdgeRepository edgeRepository;
    private final AssetRepository assetRepository;
    private final BoardCheckpointService checkpointService;
    private final AgentRuntime agentRuntime;
    private final BranchDelegator branchDelegator;
    private final MapCriticAgent criticAgent;
    private final AgentRunRecorder recorder;
    private final AgentSessionService sessionService;
    private final SkillLoader skillLoader;
    private final BoardActionApplier actionApplier;
    private final AssetService assetService;
    private final ImageGenerationService imageGenerationService;
    private final TaskEventPublisher eventPublisher;
    private final AiTaskCancellation cancellation;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final BoardService boardService;
    private final BoardRevisionService revisionService;
    private final BoardCanvasElementRepository elementRepository;
    private final BoardCanvasBindingRepository bindingRepository;

    /** 允许进度更新/重启收尾的活跃状态 */
    private static final List<AiTaskStatus> ACTIVE_STATUSES = List.of(AiTaskStatus.QUEUED, AiTaskStatus.RUNNING,
            AiTaskStatus.ABORTING);
    /** 心跳可续约的状态 */
    private static final List<AiTaskStatus> PROGRESS_STATUSES = List.of(AiTaskStatus.RUNNING,
            AiTaskStatus.ABORTING);

    public AgentPlanExecutor(AiTaskRepository taskRepository, AiTaskStepRepository stepRepository,
            ShapeRepository shapeRepository, BoardEdgeRepository edgeRepository,
            AssetRepository assetRepository,
            BoardCheckpointService checkpointService, AgentRuntime agentRuntime, BranchDelegator branchDelegator,
            MapCriticAgent criticAgent, AgentRunRecorder recorder, AgentSessionService sessionService,
            SkillLoader skillLoader,
            BoardActionApplier actionApplier, AssetService assetService,
            ImageGenerationService imageGenerationService, TaskEventPublisher eventPublisher,
            AiTaskCancellation cancellation, TransactionTemplate transactionTemplate, AppProperties properties,
            BoardService boardService, BoardRevisionService revisionService,
            BoardCanvasElementRepository elementRepository, BoardCanvasBindingRepository bindingRepository) {
        this.taskRepository = taskRepository;
        this.stepRepository = stepRepository;
        this.shapeRepository = shapeRepository;
        this.edgeRepository = edgeRepository;
        this.assetRepository = assetRepository;
        this.checkpointService = checkpointService;
        this.agentRuntime = agentRuntime;
        this.branchDelegator = branchDelegator;
        this.criticAgent = criticAgent;
        this.recorder = recorder;
        this.sessionService = sessionService;
        this.skillLoader = skillLoader;
        this.actionApplier = actionApplier;
        this.assetService = assetService;
        this.imageGenerationService = imageGenerationService;
        this.eventPublisher = eventPublisher;
        this.cancellation = cancellation;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.boardService = boardService;
        this.revisionService = revisionService;
        this.elementRepository = elementRepository;
        this.bindingRepository = bindingRepository;
    }

    /** 执行一个计划任务；异常在此统一收口 */
    public void execute(AiTask task, CurrentUser user, List<String> selectedShapeIds, UUID sessionId,
            String workerId) {
        List<AiTaskStep> steps = stepRepository.findByTaskIdOrderBySeqAsc(task.getId());
        if (steps.isEmpty()) {
            finishWithoutCheckpoint(task, "计划没有可执行的步骤", sessionId, workerId);
            return;
        }
        // 在执行任务前保存画布原来的信息便于恢复
        try {
            checkpointService.capture(task);
        } catch (RuntimeException exception) {
            log.error("保存画布检查点失败，计划未执行：taskId={} error={}", task.getId(), exception.getMessage(),
                    exception);
            finishWithoutCheckpoint(task, "保存画布检查点失败：" + message(exception), sessionId, workerId);
            return;
        }
        // 记录总步数
        int total = steps.size();
        // 当前步骤索引
        AtomicInteger activeIndex = new AtomicInteger();
        // 获取Agent任务配置
        AppProperties.Agent config = properties.ai().agent();
        // 创建一个任务运行时环境
        TaskRuntime runtime = TaskRuntime.start(task.getId(), config.maxModelCalls(), config.maxToolCalls(),
                config.maxDurationSeconds(), config.maxTotalTokens(),
                () -> cancellation.assertNotCancelled(task.getId()),
                (progressMessage, percent) -> reportProgress(task,
                        steps.get(Math.min(Math.max(0, activeIndex.get()), steps.size() - 1)).getId(),
                        activeIndex.get(), total, percent, progressMessage, workerId));
        List<String> pendingPurgeKeys = new ArrayList<>();
        List<String> createdAssetKeys = new ArrayList<>();
        // 新建节点信息汇总进会话摘要，下一轮才能按“第 N 个分支”定位到真实节点
        List<ApplyReport.CreatedShape> createdNodes = new ArrayList<>();
        AiTaskStep active = null;
        try {
            // 计划开始时读取一次会话记忆，整个计划共用；放在 try 内保证读取失败也能回退检查点
            String sessionContext = sessionService.loadMemory(sessionId).render();
            for (int index = 0; index < steps.size(); index++) {
                active = steps.get(index);
                activeIndex.set(index);
                runtime.beginStep();
                runtime.check();
                startStep(task, active, index, total, workerId);
                executeStep(task, user, active, index, total, runtime, selectedShapeIds, pendingPurgeKeys,
                        createdAssetKeys, sessionId, sessionContext, createdNodes, workerId);
            }
            finishSucceeded(task, steps, pendingPurgeKeys, sessionId, createdNodes, workerId);
        } catch (TaskAbortedException exception) {
            handleAborted(task, active, createdAssetKeys, sessionId, workerId);
        } catch (Exception exception) {
            handleFailed(task, active, exception, createdAssetKeys, sessionId, workerId);
        }
    }

    /** 按步骤类型分派；每一步单独记录一条 AgentRun */
    private void executeStep(AiTask task, CurrentUser user, AiTaskStep step, int index, int total,
            TaskRuntime runtime, List<String> selectedShapeIds, List<String> pendingPurgeKeys,
            List<String> createdAssetKeys, UUID sessionId, String sessionContext,
            List<ApplyReport.CreatedShape> createdNodes, String workerId) {
        AiTaskType type = step.getStepType();
        if (type == null) {
            throw new IllegalStateException("步骤缺少类型：" + step.getSeq());
        }
        AgentRun run = recorder.startRun(task.getId(), sessionId, null, task.getOwnerId(), task.getBoardId(),
                AgentRole.SUPERVISOR, "step-" + step.getSeq(), null);
        UUID runId = run.getId();
        Usage before = usage(runtime);
        int planProgress = (index + 1) * 100 / total;
        log.info("开始执行计划步骤：taskId={} sessionId={} runId={} seq={} type={} title={}", task.getId(),
                sessionId, runId, step.getSeq(), type, step.getTitle());
        try {
            switch (type) {
                case CLEAR_CANVAS -> executeClear(task, step, planProgress, pendingPurgeKeys, workerId);
                case GENERATE_IMAGE -> executeImage(task, step, planProgress, createdAssetKeys, workerId);
                case CANVAS_STRUCTURE -> executeLayout(task, step, planProgress, workerId);
                case GENERATE_MINDMAP, GENERATE_FLOWCHART, DOCUMENT_SUMMARY, STUDY_PLAN,
                        PRODUCT_REQUIREMENT, EDIT_ELEMENT -> {
                    ApplyReport report = executeGeneration(task, user, step, planProgress, runtime,
                            selectedShapeIds, runId, sessionId, sessionContext, workerId);
                    createdNodes.addAll(report.createdNodes());
                }
                case AGENT_PLAN -> throw new IllegalStateException("步骤不能是 AGENT_PLAN");
            }
            // 记录使用情况
            recordUsageQuietly(runId, runtime, before);
            // 记录应用步骤
            recordApplyStepQuietly(runId, step);
            // 记录运行结果
            finishRunQuietly(runId, AgentRunStatus.SUCCEEDED, null);
            publishStep(task, step);
            log.info("计划步骤完成：taskId={} runId={} seq={} 结果={}", task.getId(), runId, step.getSeq(),
                    step.getResultMessage());
        } catch (TaskAbortedException exception) {
            recordUsageQuietly(runId, runtime, before);
            finishRunQuietly(runId, AgentRunStatus.ABORTED, "任务被用户中断");
            throw exception;
        } catch (RuntimeException exception) {
            recordUsageQuietly(runId, runtime, before);
            finishRunQuietly(runId, AgentRunStatus.FAILED, message(exception));
            log.warn("计划步骤失败：taskId={} runId={} seq={} error={}", task.getId(), runId, step.getSeq(),
                    exception.getMessage());
            throw exception;
        }
    }

    /** 生成类步骤：生成动作，校验、布局、落库与步骤完成放在同一事务 */
    private ApplyReport executeGeneration(AiTask task, CurrentUser user, AiTaskStep step, int planProgress,
            TaskRuntime runtime, List<String> selectedShapeIds, UUID runId, UUID sessionId,
            String sessionContext, String workerId) {
        AiTaskType stepType = step.getStepType();
        SkillDefinition skill = skillLoader.findForTask(stepType.name()).orElse(null);
        String prompt = "总目标：" + task.getPrompt() + "\n本步要求：" + step.getBrief();
        AgentExecutionContext context = new AgentExecutionContext(task.getId(), task.getBoardId(), user,
                sessionId, runId, AgentRole.SUPERVISOR, stepType, prompt, selectedShapeIds, runtime,
                sessionContext);
        // 树型大图由 Supervisor 拆分支、Worker 并行展开；其余类型仍走单 Agent 一次生成
        List<BoardAction> actions = generateActions(context, stepType, skill);
        // 语义审查
        ReviewedActions reviewed = review(task, context, stepType, skill, actions, runtime);
        // 统计画布节点数
        int shapesBefore = countShapes(task.getBoardId()); // 生成前节点数
        int edgesBefore = countEdges(task.getBoardId()); // 生成前连线数
        ApplyReport report = applyGenerationStep(task, step, reviewed.actions(), planProgress, reviewed.note(),
                workerId);
        // 统计画布节点数
        int shapesAfter = countShapes(task.getBoardId()); // 生成后节点数
        int edgesAfter = countEdges(task.getBoardId()); // 生成后连线数
        int expectedShapes = report.createdShapes() - report.deletedShapes();
        if (shapesAfter - shapesBefore != expectedShapes) {
            throw new IllegalStateException("画布节点数量与预期不符：预期 " + expectedShapes + "，实际 "
                    + (shapesAfter - shapesBefore));
        }
        if (report.createdEdges() > 0 && edgesAfter <= edgesBefore) {
            throw new IllegalStateException("画布连线未按预期增加");
        }
        return report;
    }

    /** 生成动作：树型大图走分支委派，其余类型单 Agent 一次生成 */
    private List<BoardAction> generateActions(AgentExecutionContext context, AiTaskType stepType,
            SkillDefinition skill) {
        return branchDelegator.supports(stepType)
                ? branchDelegator.generate(context, skill)
                : generatedActions(context, skill);
    }

    /** 单 Agent 生成路径：一次模型调用产出全部动作 */
    private List<BoardAction> generatedActions(AgentExecutionContext context, SkillDefinition skill) {
        AgentResult result = agentRuntime.generate(context, skill);
        return result.actions() == null ? List.of() : result.actions();
    }

    /**
     * 可选语义审查：大图或用户明确要求时审查一次；存在 HIGH 问题时把审查意见回填给 Supervisor
     * 重新生成一轮，修正后不再复审，避免 Worker 与 Critic 反复打回。
     * MEDIUM/LOW 问题只写进步骤结果，不额外消耗模型调用。
     */
    private ReviewedActions review(AiTask task, AgentExecutionContext context, AiTaskType stepType,
            SkillDefinition skill, List<BoardAction> actions, TaskRuntime runtime) {
        if (!criticAgent.shouldReview(stepType, actions, task.getPrompt())) {
            return new ReviewedActions(actions, null);
        }
        // 审查是可选步骤：计划预算已经用尽时直接跳过，不能因为审查失败回退已生成的结果
        int usedCalls = runtime.modelCalls();
        int limitCalls = properties.ai().agent().maxModelCalls();
        if (usedCalls >= limitCalls) {
            log.warn("模型调用预算已用尽，跳过语义审查：taskId={} 已用={} 上限={}", task.getId(), usedCalls,
                    limitCalls);
            return new ReviewedActions(actions, "；模型预算已用尽，未执行语义审查");
        }
        CriticResult result = criticAgent.review(context, actions);
        if (result.issues().isEmpty()) {
            return new ReviewedActions(actions, null);
        }
        if (!result.hasBlockingIssues()) {
            return new ReviewedActions(actions, result.describe());
        }
        // 修正大致重复一次首轮生成的开销；剩余预算不够时不启动，避免修正到一半预算超限
        usedCalls = runtime.modelCalls();
        if (usedCalls * 2 > limitCalls) {
            log.warn("审查发现问题但剩余模型预算不足以修正：taskId={} 已用={} 上限={}", task.getId(), usedCalls,
                    limitCalls);
            return new ReviewedActions(actions, result.describe() + "，剩余预算不足，保留原结果");
        }
        runtime.report("审查发现高优先级问题，正在修正", 75);
        AgentExecutionContext repairContext = new AgentExecutionContext(context.taskId(), context.boardId(),
                context.user(), context.sessionId(), context.runId(), context.role(), stepType,
                context.prompt() + result.renderForRepair(), context.selectedShapeIds(), runtime,
                context.sessionContext(), context.idempotencyKey());
        List<BoardAction> repaired = generateActions(repairContext, stepType, skill);
        log.info("语义审查后已修正一轮：taskId={} 问题数={} 高优先级={}", task.getId(), result.issues().size(),
                result.issues().stream().filter(issue -> issue.severity() == CriticIssue.Severity.HIGH).count());
        return new ReviewedActions(repaired, result.describe() + "，已完成一轮修正");
    }

    private ApplyReport applyGenerationStep(AiTask task, AiTaskStep step, List<BoardAction> actions,
            int planProgress, String note, String workerId) {
        return transactionTemplate.execute(status -> {
            cancellation.assertNotCancelled(task.getId());
            String error = BoardActionValidator.validate(actions, properties.ai().agent().maxNodesPerTask());
            if (!error.isEmpty()) {
                throw new IllegalStateException("画布动作未通过校验：" + error);
            }
            ApplyReport report = actionApplier.apply(task.getBoardId(), actions);
            if (report.skipped() > 0) {
                throw new IllegalStateException("有 " + report.skipped() + " 个动作引用了不存在或不属于画布的节点");
            }
            if (report.changedShapes() == 0) {
                throw new IllegalStateException("本步没有产生任何画布变化");
            }
            step.done(note == null ? describe(report) : describe(report) + note);
            stepRepository.save(step);
            updateTaskProgress(task.getId(), workerId, planProgress, "步骤 " + step.getSeq() + " 完成：" + step.getTitle());
            return report;
        });
    }

    /** 审查后的动作与步骤结果附注 */
    private record ReviewedActions(List<BoardAction> actions, String note) {
    }

    /** 清空步骤：五张表同一事务删除并递增 revision，资产对象延后到计划成功后清理 */
    private void executeClear(AiTask task, AiTaskStep step, int planProgress, List<String> pendingPurgeKeys,
            String workerId) {
        transactionTemplate.executeWithoutResult(status -> {
            cancellation.assertNotCancelled(task.getId());
            UUID boardId = task.getBoardId();
            Board board = boardService.lockOwned(boardId, task.getOwnerId());
            List<Shape> shapes = shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
            List<BoardEdge> edges = edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId);
            List<BoardCanvasElement> elements = elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
            List<BoardCanvasBinding> bindings = bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId);
            shapeRepository.deleteByBoardId(boardId);
            edgeRepository.deleteByBoardId(boardId);
            elementRepository.deleteByBoardId(boardId);
            bindingRepository.deleteByBoardId(boardId);
            List<String> keys = assetService.deleteAllRecords(boardId, task.getOwnerId());
            pendingPurgeKeys.addAll(keys);
            revisionService.bump(board);
            step.done("删除 " + shapes.size() + " 个节点、" + edges.size() + " 条连线、" + elements.size()
                    + " 个自由元素、" + bindings.size() + " 个绑定、" + keys.size() + " 张图片");
            stepRepository.save(step);
            updateTaskProgress(task.getId(), workerId, planProgress, "步骤 " + step.getSeq() + " 完成：" + step.getTitle());
        });
        UUID boardId = task.getBoardId();
        if (!shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId).isEmpty()) {
            throw new IllegalStateException("清空后画布仍有节点");
        }
        if (!edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId).isEmpty()) {
            throw new IllegalStateException("清空后画布仍有连线");
        }
        if (!elementRepository.findByBoardIdOrderByCreatedAtAsc(boardId).isEmpty()) {
            throw new IllegalStateException("清空后画布仍有自由元素");
        }
        if (!bindingRepository.findByBoardIdOrderByCreatedAtAsc(boardId).isEmpty()) {
            throw new IllegalStateException("清空后画布仍有自由绑定");
        }
        if (!assetRepository.findByBoardIdAndOwnerIdOrderByCreatedAtAsc(boardId, task.getOwnerId()).isEmpty()) {
            throw new IllegalStateException("清空后画布仍有图片资产");
        }
    }

    /** 文生图步骤：生成图片并落资产记录，随后确认记录可查 */
    private void executeImage(AiTask task, AiTaskStep step, int planProgress, List<String> createdAssetKeys,
            String workerId) {
        byte[] imageBytes = imageGenerationService.generate(step.getBrief());
        Asset asset = assetService.createImageAsset(task.getBoardId(), task.getOwnerId(), task.getId(), imageBytes);
        createdAssetKeys.add(asset.getStorageKey());
        transactionTemplate.executeWithoutResult(status -> {
            step.done("已生成 1 张图片");
            stepRepository.save(step);
            updateTaskProgress(task.getId(), workerId, planProgress, "步骤 " + step.getSeq() + " 完成：" + step.getTitle());
        });
        if (assetRepository.findById(asset.getId()).isEmpty()) {
            throw new IllegalStateException("图片资产未落库");
        }
    }

    /** 整理步骤：只调整已有节点坐标，节点数量必须保持不变 */
    private void executeLayout(AiTask task, AiTaskStep step, int planProgress, String workerId) {
        int before = countShapes(task.getBoardId());
        transactionTemplate.executeWithoutResult(status -> {
            cancellation.assertNotCancelled(task.getId());
            actionApplier.layoutExistingBoard(task.getBoardId());
            step.done("已重新整理 " + before + " 个节点");
            stepRepository.save(step);
            updateTaskProgress(task.getId(), workerId, planProgress, "步骤 " + step.getSeq() + " 完成：" + step.getTitle());
        });
        int after = countShapes(task.getBoardId());
        if (after != before) {
            throw new IllegalStateException("整理画布后节点数量变化：整理前 " + before + "，整理后 " + after);
        }
    }

    /** 计划成功：条件迁移到 SUCCEEDED，再清理清空步骤留下的资产对象并删除检查点 */
    private void finishSucceeded(AiTask task, List<AiTaskStep> steps, List<String> pendingPurgeKeys,
            UUID sessionId, List<ApplyReport.CreatedShape> createdNodes, String workerId) {
        String resultJson = "{\"mode\":\"plan\",\"stepCount\":" + steps.size() + "}";
        transactionTemplate.executeWithoutResult(status -> {
            cancellation.assertNotCancelled(task.getId());
            int updated = taskRepository.markSucceededByWorker(task.getId(), workerId, AiTaskStatus.SUCCEEDED,
                    AiTaskStatus.RUNNING, resultJson, Instant.now());
            if (updated == 0) {
                AiTask current = taskRepository.findById(task.getId()).orElse(null);
                if (current != null && (current.isAbortRequested()
                        || current.getStatus() == AiTaskStatus.ABORTING
                        || current.getStatus() == AiTaskStatus.ABORTED)) {
                    // 用户中断在收尾瞬间到达：交给中断收尾流程回退检查点
                    throw new TaskAbortedException();
                }
                throw new IllegalStateException("任务状态已变化，无法标记成功");
            }
        });
        log.info("计划执行成功：taskId={} 步骤数={}", task.getId(), steps.size());
        // 先写会话摘要再推送 done：客户端收到 done 后立刻追问时，上一轮结果已经在上下文里
        appendSummaryQuietly(sessionId, successSummary(task, steps, createdNodes), task.getId());
        eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                TaskEvent.done(task.getId(), task.getBoardId(), AiTaskType.AGENT_PLAN.name()));
        assetService.purgeObjectsNow(pendingPurgeKeys);
        deleteCheckpointQuietly(task.getId());
    }

    /** 计划失败：先回退画布，再落步骤与任务终态，最后推送事件；回退失败保留检查点 */
    private void handleFailed(AiTask task, AiTaskStep active, Exception exception, List<String> createdAssetKeys,
            UUID sessionId, String workerId) {
        String errorMessage = truncate(message(exception));
        String restoreError = restoreQuietly(task);
        boolean restored = restoreError == null;
        String taskError = restored ? errorMessage
                : "画布回退失败：" + restoreError + "；原始错误：" + errorMessage;
        List<AiTaskStep> touched = finishSteps(task, active, AiTaskStepStatus.FAILED, errorMessage);
        Integer updated = transactionTemplate.execute(status -> taskRepository.markFailedByWorker(task.getId(),
                workerId, AiTaskStatus.FAILED, ACTIVE_STATUSES, truncate(taskError), Instant.now()));
        boolean settled = updated != null && updated > 0;
        log.error("计划执行失败：taskId={} 回退={} 结果写入={} 错误={}", task.getId(), restored ? "成功" : "失败", settled,
                errorMessage, exception);
        if (settled) {
            appendSummaryQuietly(sessionId,
                    "计划执行失败（任务 " + task.getId() + "）：" + taskError
                            + (restored ? "。画布已回退到计划开始前。" : "。画布回退失败，已保留检查点。"),
                    task.getId());
            touched.forEach(step -> publishStep(task, step));
            eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                    TaskEvent.failed(task.getId(), task.getBoardId(), taskError));
            if (restored) {
                assetService.purgeObjectsNow(createdAssetKeys);
                deleteCheckpointQuietly(task.getId());
            }
        }
    }

    /** 计划被中断：回退后当前步骤 ABORTED、剩余步骤 SKIPPED；回退失败保留检查点 */
    private void handleAborted(AiTask task, AiTaskStep active, List<String> createdAssetKeys, UUID sessionId,
            String workerId) {
        String restoreError = restoreQuietly(task);
        boolean restored = restoreError == null;
        String message = restored ? "任务已中断，画布已恢复到计划开始前"
                : "任务已中断，但画布回退失败：" + restoreError;
        List<AiTaskStep> touched = finishSteps(task, active, AiTaskStepStatus.ABORTED, message);
        Integer updated = transactionTemplate.execute(status -> taskRepository.markAbortedByWorker(task.getId(),
                workerId, AiTaskStatus.ABORTED, ACTIVE_STATUSES, Instant.now()));
        boolean settled = updated != null && updated > 0;
        log.warn("计划执行被中断：taskId={} 回退={} 结果写入={}", task.getId(), restored ? "成功" : "失败", settled);
        if (settled) {
            appendSummaryQuietly(sessionId, "计划已中断（任务 " + task.getId() + "）：" + message
                    + (restored ? "。" : "。画布回退失败，已保留检查点。"), task.getId());
            touched.forEach(step -> publishStep(task, step));
            eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                    TaskEvent.aborted(task.getId(), task.getBoardId()));
            if (restored) {
                assetService.purgeObjectsNow(createdAssetKeys);
                deleteCheckpointQuietly(task.getId());
            }
        }
    }

    /** 检查点保存失败：画布未动，不需要回退，所有步骤标记未执行 */
    private void finishWithoutCheckpoint(AiTask task, String errorMessage, UUID sessionId, String workerId) {
        List<AiTaskStep> touched = finishSteps(task, null, AiTaskStepStatus.FAILED, errorMessage);
        Integer updated = transactionTemplate.execute(status -> taskRepository.markFailedByWorker(task.getId(),
                workerId, AiTaskStatus.FAILED, ACTIVE_STATUSES, truncate(errorMessage), Instant.now()));
        boolean settled = updated != null && updated > 0;
        if (!settled) {
            return;
        }
        appendSummaryQuietly(sessionId,
                "计划执行失败（任务 " + task.getId() + "）：" + errorMessage + "。画布未发生修改。",
                task.getId());
        touched.forEach(step -> publishStep(task, step));
        eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                TaskEvent.failed(task.getId(), task.getBoardId(), errorMessage));
    }

    /** 成功摘要：一级分支的真实节点 id 放前面，后续“第 N 个分支”依赖这里；步骤结果随后 */
    private String successSummary(AiTask task, List<AiTaskStep> steps,
            List<ApplyReport.CreatedShape> createdNodes) {
        StringBuilder summary = new StringBuilder("计划已完成（任务 ").append(task.getId()).append("）。");
        List<ApplyReport.CreatedShape> branches = createdNodes.stream()
                .filter(node -> node.level() == 1)
                .toList();
        if (!branches.isEmpty()) {
            summary.append("\n一级分支：");
            int shown = Math.min(branches.size(), 10);
            for (int index = 0; index < shown; index++) {
                ApplyReport.CreatedShape branch = branches.get(index);
                if (index > 0) {
                    summary.append("；");
                }
                summary.append(index + 1).append(". ").append(abbreviate(branch.title(), 40))
                        .append("（id=").append(branch.id()).append("）");
            }
            if (branches.size() > shown) {
                summary.append("；等 ").append(branches.size()).append(" 个");
            }
        }
        summary.append("\n步骤：");
        for (AiTaskStep step : steps) {
            summary.append("\n").append(step.getSeq()).append(". ").append(step.getTitle());
            if (step.getResultMessage() != null && !step.getResultMessage().isBlank()) {
                summary.append("：").append(step.getResultMessage());
            }
        }
        return summary.toString();
    }

    /** 截断过长标题，保留开头部分 */
    private String abbreviate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength) + "……";
    }

    /** 摘要写入失败只记日志，不影响任务终态与画布结果 */
    private void appendSummaryQuietly(UUID sessionId, String content, UUID taskId) {
        if (sessionId == null) {
            return;
        }
        try {
            sessionService.appendTaskSummary(sessionId, content, taskId);
        } catch (RuntimeException exception) {
            log.warn("写入会话任务摘要失败：sessionId={} taskId={} error={}", sessionId, taskId,
                    exception.getMessage());
        }
    }

    /**
     * 落步骤终态：当前步骤 FAILED/ABORTED，其后仍未开始的步骤 SKIPPED。
     * 返回本次变更的步骤，供提交后推送事件。
     */
    private List<AiTaskStep> finishSteps(AiTask task, AiTaskStep active, AiTaskStepStatus activeStatus,
            String message) {
        List<AiTaskStep> touched = new ArrayList<>();
        transactionTemplate.executeWithoutResult(status -> {
            List<AiTaskStep> rows = stepRepository.findByTaskIdOrderBySeqAsc(task.getId());
            for (AiTaskStep row : rows) {
                if (active != null && row.getId().equals(active.getId())) {
                    if (activeStatus == AiTaskStepStatus.FAILED) {
                        row.fail(message);
                    } else {
                        row.abort(message);
                    }
                    touched.add(stepRepository.save(row));
                } else if ((active == null || row.getSeq() > active.getSeq())
                        && row.getStatus() == AiTaskStepStatus.PENDING) {
                    row.skip();
                    touched.add(stepRepository.save(row));
                }
            }
        });
        return touched;
    }

    /** 开始步骤：更新步骤状态与任务进度，提交后推送步骤事件 */
    private void startStep(AiTask task, AiTaskStep step, int index, int total, String workerId) {
        step.start("正在执行");
        transactionTemplate.executeWithoutResult(status -> {
            stepRepository.save(step);
            updateTaskProgress(task.getId(), workerId, index * 100 / total,
                    "步骤 " + (index + 1) + "/" + total + "：" + step.getTitle());
        });
        publishStep(task, step);
    }

    /** 步骤内百分比换算为计划级进度；进度上报失败不影响执行 */
    private void reportProgress(AiTask task, UUID stepId, int index, int total, int percent, String message,
            String workerId) {
        if (message == null || message.isBlank()) {
            return;
        }
        String safeMessage = abbreviate(message.trim(), 240);
        int planProgress = Math.min(99, (index * 100 + Math.max(0, Math.min(percent, 100))) / total);
        boolean updated = false;
        try {
            updated = updateTaskProgress(task.getId(), workerId, planProgress, safeMessage);
        } catch (RuntimeException exception) {
            log.warn("更新任务进度失败：taskId={} error={}", task.getId(), exception.getMessage());
        }
        appendWorkLogQuietly(stepId, safeMessage);
        if (updated) {
            eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                    TaskEvent.progress(task.getId(), task.getBoardId(), planProgress, safeMessage));
        }
    }

    /** 把一条工作过程信息追加到当前步骤的 workLogs，失败不影响任务主流程 */
    private void appendWorkLogQuietly(UUID stepId, String message) {
        if (stepId == null || message == null || message.isBlank()) {
            return;
        }
        try {
            synchronized (workLogLock) {
                stepRepository.findById(stepId).ifPresent(step -> {
                    step.appendWorkLog(message);
                    stepRepository.save(step);
                });
            }
        } catch (RuntimeException exception) {
            log.warn("追加步骤工作日志失败：stepId={} error={}", stepId, exception.getMessage());
        }
    }

    /**
     * 条件更新任务进度并顺带续锁：只允许锁持有者更新 RUNNING/ABORTING 任务，
     * 过期进度不会覆盖终态；返回 false 表示任务已不由当前 worker 推进，不再推送进度事件。
     */
    private boolean updateTaskProgress(UUID taskId, String workerId, int progress, String message) {
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(properties.ai().task().lockTtlSeconds());
        int updated = taskRepository.updateProgressIfActive(taskId, workerId,
                Math.max(0, Math.min(progress, 100)), message, now, expiresAt, PROGRESS_STATUSES);
        return updated > 0;
    }

    private void publishStep(AiTask task, AiTaskStep step) {
        eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                TaskEvent.step(task.getId(), task.getBoardId(), step.getId(), step.getSeq(),
                        step.getStepType() == null ? null : step.getStepType().name(), step.getTitle(),
                        step.getStatus().name(), step.getProgress(), step.getMessage()));
    }

    /** 恢复画布；成功返回 null，失败返回原因 */
    private String restoreQuietly(AiTask task) {
        try {
            checkpointService.restore(task);
            return null;
        } catch (RuntimeException exception) {
            log.error("画布回退失败：taskId={} boardId={} error={}", task.getId(), task.getBoardId(),
                    exception.getMessage(), exception);
            return message(exception);
        }
    }

    private void deleteCheckpointQuietly(UUID taskId) {
        try {
            checkpointService.delete(taskId);
        } catch (RuntimeException exception) {
            log.warn("删除画布检查点失败：taskId={} error={}", taskId, exception.getMessage());
        }
    }

    private void recordApplyStepQuietly(UUID runId, AiTaskStep step) {
        try {
            recorder.recordStep(runId, AgentStepType.APPLY, null,
                    Map.of("stepType", step.getStepType().name(), "seq", step.getSeq()),
                    step.getResultMessage(), 0, null);
        } catch (RuntimeException exception) {
            log.warn("记录 Agent 应用步骤失败：runId={} error={}", runId, exception.getMessage());
        }
    }

    private Usage usage(TaskRuntime runtime) {
        return new Usage(runtime.modelCalls(), runtime.toolCalls(), runtime.promptTokens(),
                runtime.completionTokens());
    }

    /** 按步骤记录用量差值，避免同一计划的多个步骤重复累计 */
    private void recordUsageQuietly(UUID runId, TaskRuntime runtime, Usage before) {
        int modelCalls = runtime.modelCalls() - before.modelCalls;
        int toolCalls = runtime.toolCalls() - before.toolCalls;
        int promptTokens = runtime.promptTokens() - before.promptTokens;
        int completionTokens = runtime.completionTokens() - before.completionTokens;
        if (modelCalls == 0 && toolCalls == 0 && promptTokens == 0 && completionTokens == 0) {
            return;
        }
        try {
            recorder.addUsage(runId, modelCalls, toolCalls, promptTokens, completionTokens, runtime.lastModel());
        } catch (RuntimeException exception) {
            log.warn("写入 Agent 用量失败：runId={} error={}", runId, exception.getMessage());
        }
    }

    private void finishRunQuietly(UUID runId, AgentRunStatus status, String errorMessage) {
        try {
            recorder.finishRun(runId, status, null, errorMessage);
        } catch (RuntimeException exception) {
            log.warn("结束 Agent 运行记录失败：runId={} status={} error={}", runId, status,
                    exception.getMessage());
        }
    }

    private int countShapes(UUID boardId) {
        return shapeRepository.findByBoardIdOrderByCreatedAtAsc(boardId).size();
    }

    private int countEdges(UUID boardId) {
        return edgeRepository.findByBoardIdOrderBySortOrderAscCreatedAtAsc(boardId).size();
    }

    private String describe(ApplyReport report) {
        List<String> parts = new ArrayList<>();
        if (report.createdShapes() > 0) {
            parts.add("新增 " + report.createdShapes() + " 个节点");
        }
        if (report.createdEdges() > 0) {
            parts.add("新增 " + report.createdEdges() + " 条连线");
        }
        if (report.updatedShapes() > 0) {
            parts.add("更新 " + report.updatedShapes() + " 个节点");
        }
        if (report.deletedShapes() > 0) {
            parts.add("删除 " + report.deletedShapes() + " 个节点");
        }
        return String.join("、", parts);
    }

    private String message(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }

    /** error_message 列长度 */
    private String truncate(String value) {
        return value == null || value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    /** 单个步骤开始前的累计用量快照 */
    private record Usage(int modelCalls, int toolCalls, int promptTokens, int completionTokens) {
    }
}
