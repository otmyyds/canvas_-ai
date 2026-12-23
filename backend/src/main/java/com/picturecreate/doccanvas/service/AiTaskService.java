package com.picturecreate.doccanvas.service;

import org.springframework.context.annotation.Profile;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.picturecreate.doccanvas.api.dto.AiTaskDtos.AiTaskResponse;
import com.picturecreate.doccanvas.api.dto.TaskEvent;
import com.picturecreate.doccanvas.config.AppProperties;
import com.picturecreate.doccanvas.domain.AgentRole;
import com.picturecreate.doccanvas.domain.AgentRun;
import com.picturecreate.doccanvas.domain.AgentRunStatus;
import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.AiTaskStatus;
import com.picturecreate.doccanvas.domain.AiTaskStep;
import com.picturecreate.doccanvas.domain.AiTaskType;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.AgentRunRepository;
import com.picturecreate.doccanvas.repository.AiTaskRepository;
import com.picturecreate.doccanvas.repository.AiTaskStepRepository;
import com.picturecreate.doccanvas.repository.UserAccountRepository;
import com.picturecreate.doccanvas.service.ai.WorkerIdentity;
import com.picturecreate.doccanvas.service.ai.agent.AgentPlanExecutor;
import com.picturecreate.doccanvas.service.ai.agent.AgentRunRecorder;
import com.picturecreate.doccanvas.service.ai.agent.PlanDraft;
import com.picturecreate.doccanvas.service.ai.llm.TaskAbortedException;
import com.picturecreate.doccanvas.service.async.AiTaskStreamProducer;

/**
 * AI 任务编排服务：负责计划任务的创建、认领与回收，执行本身交给 AgentPlanExecutor。
 *
 * 任务状态机：CREATED → QUEUED → RUNNING → SUCCEEDED / FAILED / ABORTED
 *
 * 本类的事务与并发规则：
 * 1. 任务由 Redis Stream 消费者线程拉起，该线程上没有任何事务包裹，状态变更统一通过条件 UPDATE 完成。
 * 2. 创建计划先锁 boards 行再 COUNT+INSERT，与认领、检查点抓取/恢复共用同一把画布行锁。
 * 3. 外部 I/O（对象存储、Redis、WebSocket 推送、Stream 投递）一律放在事务提交之后。
 * 4. 启动回收在消费者启动之前执行（@Order(0) < 消费者 100），只接管本实例旧锁或已过期锁。
 */
@Profile("!lite")
@Service
public class AiTaskService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiTaskService.class);

    /** 序列化/反序列化任务上下文 JSON（选中元素 id 列表） */
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** 活跃状态集合（占用并发配额的任务状态） */
    private static final List<AiTaskStatus> ACTIVE_STATUSES = List.of(AiTaskStatus.QUEUED, AiTaskStatus.RUNNING,
            AiTaskStatus.ABORTING);

    /** 忙碌状态集合（已认领、正在执行或等待中断收敛） */
    private static final List<AiTaskStatus> BUSY_STATUSES = List.of(AiTaskStatus.RUNNING, AiTaskStatus.ABORTING);

    /** 允许进度/心跳续约的状态集合 */
    private static final List<AiTaskStatus> PROGRESS_STATUSES = List.of(AiTaskStatus.RUNNING, AiTaskStatus.ABORTING);

    private final BoardService boardService;
    private final AiTaskRepository taskRepository;
    private final AiTaskStepRepository stepRepository;
    private final AgentRunRepository agentRunRepository;
    private final QuotaService quotaService;
    private final UserAccountRepository userAccountRepository;
    private final TaskEventPublisher eventPublisher;
    private final AiTaskStreamProducer aiTaskStreamProducer;
    private final AppProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final AgentRunRecorder agentRunRecorder;
    private final AgentPlanExecutor planExecutor;
    private final AiTaskCancellation cancellation;
    private final BoardCheckpointService checkpointService;
    private final WorkerIdentity workerIdentity;
    private final AiTaskHeartbeat heartbeat;

    /** 启动回收完成后才允许定时回收接管过期锁，避免启动阶段定时任务抢先处理 */
    private volatile boolean startupRecoveryCompleted = false;

    public AiTaskService(BoardService boardService, AiTaskRepository taskRepository,
            AiTaskStepRepository stepRepository, AgentRunRepository agentRunRepository,
            QuotaService quotaService, UserAccountRepository userAccountRepository,
            TaskEventPublisher eventPublisher, AiTaskStreamProducer aiTaskStreamProducer,
            AppProperties properties, TransactionTemplate transactionTemplate, AgentRunRecorder agentRunRecorder,
            AgentPlanExecutor planExecutor, AiTaskCancellation cancellation,
            BoardCheckpointService checkpointService, WorkerIdentity workerIdentity, AiTaskHeartbeat heartbeat) {
        this.boardService = boardService;
        this.taskRepository = taskRepository;
        this.stepRepository = stepRepository;
        this.agentRunRepository = agentRunRepository;
        this.quotaService = quotaService;
        this.userAccountRepository = userAccountRepository;
        this.eventPublisher = eventPublisher;
        this.aiTaskStreamProducer = aiTaskStreamProducer;
        this.properties = properties;
        this.transactionTemplate = transactionTemplate;
        this.agentRunRecorder = agentRunRecorder;
        this.planExecutor = planExecutor;
        this.cancellation = cancellation;
        this.checkpointService = checkpointService;
        this.workerIdentity = workerIdentity;
        this.heartbeat = heartbeat;
    }

    /**
     * 创建计划任务：一个 AGENT_PLAN 任务加 N 条有序步骤。
     * 先锁画布行再统计并发与插入，消除 count-then-insert 竞态；
     * 支持幂等键，同一用户同一幂等键重复提交时返回已有任务。
     */
    @Transactional
    public AiTaskResponse createPlan(UUID boardId, CurrentUser user, String goal, List<PlanDraft> steps,
            List<String> selectedShapeIds, UUID sessionId, String idempotencyKey) {
        boardService.lockOwned(boardId, user.id());
        String normalizedKey = normalizeIdempotencyKey(idempotencyKey);
        if (normalizedKey != null) {
            Optional<AiTask> existing = taskRepository.findByOwnerIdAndIdempotencyKey(user.id(), normalizedKey);
            if (existing.isPresent()) {
                log.info("命中幂等键，返回已有任务：taskId={} idempotencyKey={}", existing.get().getId(), normalizedKey);
                return response(existing.get(), user);
            }
        }
        // 锁用户行，避免同一用户在不同画布上并发创建时突破每用户并发上限
        userAccountRepository.findByIdForUpdate(user.id())
                .orElseThrow(() -> new NotFoundException("用户不存在"));
        enforceConcurrency(boardId, user);
        // 与任务创建同一事务：超限抛 429，回滚本次任务名额
        quotaService.reserveTask(user);
        AiTask task = new AiTask(boardId, user.id(), AiTaskType.AGENT_PLAN, goal);
        task.setContextJson(contextJson(selectedShapeIds, sessionId));
        if (normalizedKey != null) {
            task.assignIdempotencyKey(normalizedKey);
        }
        AiTask saved = taskRepository.save(task);
        for (int index = 0; index < steps.size(); index++) {
            PlanDraft draft = steps.get(index);
            AiTaskType stepType = AiTaskType.valueOf(draft.type().trim().toUpperCase(Locale.ROOT));
            stepRepository.save(new AiTaskStep(saved.getId(), index + 1, stepType, draft.title(),
                    draft.description(), draft.brief()));
        }
        log.info("AI 计划任务已创建：taskId={} boardId={} 步骤数={} 目标={} 选中图形={}", saved.getId(), boardId,
                steps.size(), goal, selectedShapeIds == null ? 0 : selectedShapeIds.size());
        // 事件推送与异步调度都放在事务提交之后，订阅方与消费者必须先看到已提交的任务行
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                eventPublisher.publishQuietly(boardId, saved.getId(),
                        TaskEvent.created(saved.getId(), boardId, AiTaskType.AGENT_PLAN.name()));
                aiTaskStreamProducer.send(saved.getId());
            }
        });
        return get(saved.getId(), user);
    }

    private String normalizeIdempotencyKey(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > 255) {
            throw new IllegalArgumentException("幂等键长度不能超过 255");
        }
        return trimmed;
    }

    /** 查询画布下所有任务（含步骤），按创建时间倒序 */
    @Transactional(readOnly = true)
    public List<AiTaskResponse> list(UUID boardId, CurrentUser user) {
        boardService.getOwned(boardId, user);
        return taskRepository.findByBoardIdAndOwnerIdOrderByCreatedAtDesc(boardId, user.id()).stream()
                .map(task -> response(task, user))
                .toList();
    }

    /** 查询单个任务详情（含步骤） */
    @Transactional(readOnly = true)
    public AiTaskResponse get(UUID taskId, CurrentUser user) {
        AiTask task = taskRepository.findByIdAndOwnerId(taskId, user.id())
                .orElseThrow(() -> new NotFoundException("AI 任务不存在"));
        return response(task, user);
    }

    /**
     * 中断任务：条件 UPDATE 设置 abort_requested 并把活跃任务置为 ABORTING。
     * Redis 取消标记放在事务提交后写入，避免 Redis 异常或事务回滚产生不一致。
     */
    @Transactional
    public AiTaskResponse abort(UUID taskId, CurrentUser user) {
        taskRepository.findByIdAndOwnerId(taskId, user.id())
                .orElseThrow(() -> new NotFoundException("AI 任务不存在"));
        Instant now = Instant.now();
        int updated = taskRepository.requestAbort(taskId, user.id(), AiTaskStatus.QUEUED, AiTaskStatus.RUNNING,
                AiTaskStatus.ABORTING, ACTIVE_STATUSES, now.plusSeconds(lockTtlSeconds()));
        AiTask current = taskRepository.findByIdAndOwnerId(taskId, user.id())
                .orElseThrow(() -> new NotFoundException("AI 任务不存在"));
        if (updated > 0) {
            UUID boardId = current.getBoardId();
            int progress = current.getProgress();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cancellation.markCancelled(taskId);
                    eventPublisher.publishQuietly(boardId, taskId, TaskEvent.progress(taskId, boardId, progress,
                            "已请求中断，任务会在下一个安全检查点停止"));
                }
            });
        }
        return response(current, user);
    }

    /**
     * 由 Stream 消费者触发执行任务。
     * 幂等守卫：终态跳过；在画布行锁内校验同画布无其他忙碌任务后原子认领 QUEUED。
     */
    public void executeTask(UUID taskId) {
        AiTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            log.warn("任务不存在，跳过执行：taskId={}", taskId);
            return;
        }
        if (isTerminal(task.getStatus())) {
            log.info("任务已处于终态，跳过执行：taskId={} status={}", taskId, task.getStatus());
            return;
        }
        if (task.getStatus() != AiTaskStatus.QUEUED) {
            log.info("任务当前状态不可认领，跳过执行：taskId={} status={}", taskId, task.getStatus());
            return;
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(lockTtlSeconds());
        String workerId = workerId();
        Boolean claimed = transactionTemplate.execute(status -> {
            // 与用户编辑/检查点共用画布行锁，再校验同画布没有其他执行中的写入任务
            boardService.lockOwned(task.getBoardId(), task.getOwnerId());
            long busy = taskRepository.countByBoardIdAndStatusInAndIdNot(task.getBoardId(), BUSY_STATUSES, taskId);
            if (busy > 0) {
                log.info("同画布仍有执行中的任务，暂不认领：taskId={} boardId={} busy={}", taskId, task.getBoardId(),
                        busy);
                return false;
            }
            return taskRepository.claimQueued(taskId, AiTaskStatus.QUEUED, AiTaskStatus.RUNNING, workerId, now,
                    expiresAt, "启动任务") == 1;
        });
        if (!Boolean.TRUE.equals(claimed)) {
            AiTask latest = taskRepository.findById(taskId).orElse(null);
            if (latest != null && latest.getStatus() == AiTaskStatus.QUEUED
                    && latest.getAttemptCount() >= latest.getMaxAttempts()) {
                String error = "任务执行重试次数已用尽";
                int failed = taskRepository.markFailedIfQueued(taskId, AiTaskStatus.QUEUED, AiTaskStatus.FAILED,
                        error, Instant.now());
                if (failed > 0) {
                    log.error("任务重试次数耗尽，标记失败：taskId={} attempts={}/{}", taskId,
                            latest.getAttemptCount(), latest.getMaxAttempts());
                    eventPublisher.publishQuietly(latest.getBoardId(), taskId,
                            TaskEvent.failed(taskId, latest.getBoardId(), error));
                }
                return;
            }
            log.info("任务未被认领（已被其他消费者认领或状态已变化）：taskId={}", taskId);
            return;
        }
        heartbeat.register(taskId, workerId);
        try {
            runTask(taskId, workerId);
        } finally {
            heartbeat.unregister(taskId);
        }
    }

    private boolean isTerminal(AiTaskStatus status) {
        return status == AiTaskStatus.SUCCEEDED || status == AiTaskStatus.FAILED || status == AiTaskStatus.ABORTED;
    }

    private String workerId() {
        return workerIdentity.instanceId() + ":" + Thread.currentThread().getName();
    }

    private long lockTtlSeconds() {
        return properties.ai().task().lockTtlSeconds();
    }

    /** 认领成功后进入计划执行；执行器内部已完成回退与步骤收尾 */
    private void runTask(UUID taskId, String workerId) {
        try {
            // 排队期间可能已被用户中断：启动前再检查一次
            cancellation.assertNotCancelled(taskId);
            AiTask task = taskRepository.findById(taskId).orElseThrow();
            begin(task);
            log.info("任务开始执行：taskId={} type={} boardId={}", taskId, task.getType(), task.getBoardId());
            if (task.getType() != AiTaskType.AGENT_PLAN) {
                throw new IllegalStateException("未知任务类型：" + task.getType());
            }
            planExecutor.execute(task, ownerUser(task.getOwnerId()),
                    parseStringList(task.getContextJson(), "selectedShapeIds"),
                    parseUuid(task.getContextJson(), "sessionId"), workerId);
        } catch (TaskAbortedException exception) {
            // 执行器启动前的取消：此时还没有检查点，画布未动
            finishRunningRunsQuietly(taskId, AgentRunStatus.ABORTED, "任务被用户中断");
            markAborted(taskId, workerId);
        } catch (Exception exception) {
            finishRunningRunsQuietly(taskId, AgentRunStatus.FAILED, exception.getMessage());
            markFailed(taskId, workerId, exception);
        }
    }

    /** 任务启动：状态已由原子认领更新为 RUNNING，这里只推送进度事件 */
    private void begin(AiTask task) {
        log.info("任务开始执行（已认领）：taskId={} status={}", task.getId(), task.getStatus());
        eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                TaskEvent.progress(task.getId(), task.getBoardId(), 3, "任务已启动，Agent 正在准备"));
    }

    /** 结束运行记录；审计写入失败只记日志，不反向覆盖任务状态 */
    private void finishRunningRunsQuietly(UUID taskId, AgentRunStatus status, String errorMessage) {
        try {
            agentRunRecorder.finishRunningRuns(taskId, status, errorMessage);
        } catch (Exception exception) {
            log.warn("关闭运行记录失败：taskId={} status={} error={}", taskId, status, exception.getMessage());
        }
    }

    /** 任务中断收尾：只允许锁持有者把活跃任务改为 ABORTED，更新成功才推送事件 */
    private void markAborted(UUID taskId, String workerId) {
        int updated = taskRepository.markAbortedByWorker(taskId, workerId, AiTaskStatus.ABORTED, ACTIVE_STATUSES,
                Instant.now());
        if (updated == 0) {
            log.info("任务状态已不由当前 worker 持有，跳过中断收尾：taskId={} workerId={}", taskId, workerId);
            return;
        }
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        log.info("任务已中断：taskId={}", taskId);
        eventPublisher.publishQuietly(task.getBoardId(), taskId, TaskEvent.aborted(taskId, task.getBoardId()));
    }

    /** 任务失败收尾：条件更新 FAILED 并推送 failed 事件 */
    private void markFailed(UUID taskId, String workerId, Exception exception) {
        String error = exception.getMessage() == null ? "任务失败" : exception.getMessage();
        log.error("任务失败：taskId={} error={}", taskId, error, exception);
        int updated = taskRepository.markFailedByWorker(taskId, workerId, AiTaskStatus.FAILED, ACTIVE_STATUSES,
                error, Instant.now());
        if (updated == 0) {
            log.info("任务状态已不由当前 worker 持有，跳过失败收尾：taskId={} workerId={}", taskId, workerId);
            return;
        }
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        eventPublisher.publishQuietly(task.getBoardId(), taskId,
                TaskEvent.failed(taskId, task.getBoardId(), error));
    }

    /**
     * 应用启动时回收遗留的活跃任务，排在 Stream 消费者启动之前执行：
     * - QUEUED 任务重新投递到 Stream，而不是直接判死；
     * - RUNNING/ABORTING 只接管本实例旧锁（instance-id 前缀）或已过期锁，其他实例未过期任务跳过；
     * - 接管后先回退检查点，再按中断标记/重试次数落 ABORTED、重新排队或 FAILED；
     * - 回退失败时保留检查点不删除。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void recoverStaleTasksOnStartup() {
        try {
            String ownPattern = workerIdentity.instanceId() + ":%";
            List<AiTask> stale = taskRepository.findByStatusIn(ACTIVE_STATUSES);
            if (!stale.isEmpty()) {
                log.info("启动回收遗留活跃任务：{} 个", stale.size());
            }
            for (AiTask task : stale) {
                try {
                    if (task.getStatus() == AiTaskStatus.QUEUED) {
                        aiTaskStreamProducer.send(task.getId());
                        continue;
                    }
                    recoverTask(task, ownPattern);
                } catch (Exception exception) {
                    log.warn("启动回收任务失败 taskId={} error={}", task.getId(), exception.getMessage());
                }
            }
        } finally {
            startupRecoveryCompleted = true;
        }
    }

    /**
     * 定时回收 RUNNING/ABORTING 且锁已过期的僵尸任务。
     * 锁仍在有效期内的任务说明 worker 还活着并在刷新心跳，跳过。
     */
    @Scheduled(fixedDelay = 5000)
    public void reapZombieTasks() {
        if (!startupRecoveryCompleted) {
            return;
        }
        List<AiTask> active = taskRepository.findByStatusIn(BUSY_STATUSES);
        if (active.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        for (AiTask task : active) {
            if (task.getLockExpiresAt() != null && task.getLockExpiresAt().isAfter(now)) {
                continue;
            }
            try {
                recoverTask(task, null);
            } catch (Exception exception) {
                log.warn("回收僵尸任务失败 taskId={} error={}", task.getId(), exception.getMessage());
            }
        }
    }

    /**
     * 回收单个僵尸任务：先用条件 UPDATE 抢占锁（只抢已过期或匹配 ownPattern 的），
     * 再回退检查点并按状态决定终态。抢占失败说明其他实例已接手，直接跳过。
     */
    private void recoverTask(AiTask task, String ownPattern) {
        String reclaimerId = workerIdentity.instanceId() + ":reaper-" + UUID.randomUUID();
        Instant now = Instant.now();
        int claimed = taskRepository.claimForRecovery(task.getId(), reclaimerId, ACTIVE_STATUSES, now,
                now.plusSeconds(lockTtlSeconds()), ownPattern);
        if (claimed == 0) {
            log.info("僵尸任务已被其他实例接管或锁未过期，跳过：taskId={} status={} lockedBy={} expiresAt={}",
                    task.getId(), task.getStatus(), task.getLockedBy(), task.getLockExpiresAt());
            return;
        }
        AiTask current = taskRepository.findById(task.getId()).orElse(null);
        if (current == null) {
            return;
        }
        // 回退画布检查点：恢复失败保留检查点，任务直接落 FAILED，避免丢失最后可恢复状态
        String restoreError = null;
        if (current.getType() == AiTaskType.AGENT_PLAN) {
            try {
                checkpointService.restore(current);
            } catch (RuntimeException exception) {
                restoreError = exception.getMessage() == null
                        ? exception.getClass().getSimpleName()
                        : exception.getMessage();
                log.warn("回收任务回退画布失败：taskId={} error={}", task.getId(), restoreError);
            }
        }
        Instant finishedAt = Instant.now();
        if (restoreError != null) {
            String error = truncate("任务回收时画布回退失败：" + restoreError);
            int updated = taskRepository.markFailedByReclaimer(task.getId(), reclaimerId, AiTaskStatus.FAILED,
                    ACTIVE_STATUSES, error, finishedAt);
            if (updated > 0) {
                finishRunningRunsQuietly(task.getId(), AgentRunStatus.FAILED, error);
                eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                        TaskEvent.failed(task.getId(), task.getBoardId(), error));
                log.warn("僵尸任务回退失败已标记失败并保留检查点：taskId={}", task.getId());
            }
            return;
        }
        // 画布已恢复（或本来就没有检查点）：按中断标记与重试次数决定终态
        boolean aborted = current.isAbortRequested() || current.getStatus() == AiTaskStatus.ABORTING;
        if (aborted) {
            int updated = taskRepository.markAbortedByReclaimer(task.getId(), reclaimerId, AiTaskStatus.ABORTED,
                    ACTIVE_STATUSES, finishedAt);
            if (updated > 0) {
                finishRunningRunsQuietly(task.getId(), AgentRunStatus.ABORTED, "任务中断后回收");
                eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                        TaskEvent.aborted(task.getId(), task.getBoardId()));
                log.info("僵尸任务已回退并标记中断：taskId={}", task.getId());
            }
            deleteCheckpointQuietly(task.getId());
            return;
        }
        if (current.getAttemptCount() < current.getMaxAttempts()) {
            int updated = taskRepository.requeueByReclaimer(task.getId(), reclaimerId, AiTaskStatus.QUEUED,
                    ACTIVE_STATUSES, finishedAt);
            if (updated > 0) {
                log.info("僵尸任务已回退并重新排队：taskId={} attempt={}/{}", task.getId(),
                        current.getAttemptCount(), current.getMaxAttempts());
                aiTaskStreamProducer.send(task.getId());
            }
            deleteCheckpointQuietly(task.getId());
            return;
        }
        String error = truncate("任务执行多次中断（已尝试 " + current.getAttemptCount() + " 次），已终止");
        int updated = taskRepository.markFailedByReclaimer(task.getId(), reclaimerId, AiTaskStatus.FAILED,
                ACTIVE_STATUSES, error, finishedAt);
        if (updated > 0) {
            finishRunningRunsQuietly(task.getId(), AgentRunStatus.FAILED, error);
            eventPublisher.publishQuietly(task.getBoardId(), task.getId(),
                    TaskEvent.failed(task.getId(), task.getBoardId(), error));
            log.warn("僵尸任务重试次数耗尽，标记失败：taskId={} attempts={}", task.getId(),
                    current.getAttemptCount());
        }
        deleteCheckpointQuietly(task.getId());
    }

    /** 删除检查点；审计数据清理失败只记日志，不影响任务终态 */
    private void deleteCheckpointQuietly(UUID taskId) {
        try {
            checkpointService.delete(taskId);
        } catch (RuntimeException exception) {
            log.warn("删除画布检查点失败：taskId={} error={}", taskId, exception.getMessage());
        }
    }

    private String truncate(String value) {
        return value == null || value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    /** 任务 owner 转为工具可用的当前用户 */
    private CurrentUser ownerUser(UUID ownerId) {
        UserAccount user = userAccountRepository.findById(ownerId)
                .orElseThrow(() -> new IllegalStateException("任务归属用户不存在：" + ownerId));
        return new CurrentUser(user.getId(), user.getEmail(), user.getDisplayName());
    }

    /** 把选中元素与会话 id 序列化为 JSON，存入任务 context_json */
    private String contextJson(List<String> shapeIds, UUID sessionId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("selectedShapeIds", shapeIds == null ? List.of() : shapeIds);
        if (sessionId != null) {
            payload.put("sessionId", sessionId.toString());
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(payload);
        } catch (Exception exception) {
            log.warn("序列化任务上下文失败：{}", exception.getMessage());
            return null;
        }
    }

    /** 从 context_json 解析 UUID；缺失或非法返回 null（无会话的任务不写会话摘要） */
    private UUID parseUuid(String contextJson, String key) {
        if (contextJson == null || contextJson.isBlank()) {
            return null;
        }
        try {
            Map<?, ?> root = OBJECT_MAPPER.readValue(contextJson, Map.class);
            Object value = root.get(key);
            return value == null ? null : UUID.fromString(String.valueOf(value));
        } catch (Exception exception) {
            log.warn("解析任务上下文 UUID 失败：key={} error={}", key, exception.getMessage());
            return null;
        }
    }

    /** 从 context_json 解析指定 key 的字符串列表，缺失/非法/为空返回空列表 */
    @SuppressWarnings("unchecked")
    private List<String> parseStringList(String contextJson, String key) {
        if (contextJson == null || contextJson.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> root = OBJECT_MAPPER.readValue(contextJson, Map.class);
            Object value = root.get(key);
            if (!(value instanceof List<?> list)) {
                return List.of();
            }
            return list.stream().map(String::valueOf).toList();
        } catch (Exception exception) {
            log.warn("解析任务上下文 JSON 失败：{}", exception.getMessage());
            return List.of();
        }
    }

    /** 任务响应：步骤 + 按运行记录汇总的成本信息 */
    private AiTaskResponse response(AiTask task, CurrentUser user) {
        List<AiTaskStep> steps = stepRepository.findByTaskIdOrderBySeqAsc(task.getId());
        long modelCalls = 0;
        long toolCalls = 0;
        long totalTokens = 0;
        long branchCount = 0;
        for (AgentRun run : agentRunRepository.findByTaskIdAndOwnerId(task.getId(), user.id())) {
            if (run.getRole() == AgentRole.BRANCH_WORKER) {
                branchCount++;
            }
            // 分支与审查运行会把用量同时记到父运行，只汇总顶层运行避免重复计数
            if (run.getParentRunId() == null) {
                modelCalls += run.getModelCalls();
                toolCalls += run.getToolCalls();
                totalTokens += run.getTotalTokens();
            }
        }
        return AiTaskResponse.from(task, steps, modelCalls, toolCalls, totalTokens, branchCount);
    }

    /** 并发控制：每用户最多 N 个活跃任务、每画布最多 M 个写入型任务 */
    private void enforceConcurrency(UUID boardId, CurrentUser user) {
        AppProperties.Task taskConfig = properties.ai().task();
        long runningForUser = taskRepository.countByOwnerIdAndStatusIn(user.id(), ACTIVE_STATUSES);
        if (runningForUser >= taskConfig.perUserConcurrency()) {
            throw new IllegalStateException("当前用户正在执行的 AI 任务过多");
        }
        long runningForBoard = taskRepository.countByBoardIdAndStatusIn(boardId, ACTIVE_STATUSES);
        if (runningForBoard >= taskConfig.perBoardWriteConcurrency()) {
            throw new IllegalStateException("当前画布已有写入型 AI 任务正在执行");
        }
    }
}
