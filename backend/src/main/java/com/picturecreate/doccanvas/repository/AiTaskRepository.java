package com.picturecreate.doccanvas.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.AiTaskStatus;

/**
 * AI 任务数据访问层。
 * 查询按画布+owner 隔离；所有状态迁移都走带条件的 UPDATE：
 * - 只有满足当前状态 / worker 锁归属的行才会被更新，返回行数 0 表示状态已被其他流程改变；
 * - 避免旧实体 save 覆盖终态（如过期进度把 ABORTED 改回 RUNNING）。
 */
public interface AiTaskRepository extends JpaRepository<AiTask, UUID> {

    /** 画布下所有任务（按创建时间倒序，最新的在最前） */
    List<AiTask> findByBoardIdAndOwnerIdOrderByCreatedAtDesc(UUID boardId, UUID ownerId);

    /** 单个任务（校验 owner，他人任务查不到） */
    Optional<AiTask> findByIdAndOwnerId(UUID id, UUID ownerId);

    /** 幂等键查询：同一用户同一幂等键最多一个任务 */
    Optional<AiTask> findByOwnerIdAndIdempotencyKey(UUID ownerId, String idempotencyKey);

    /** 该用户当前活跃任务数（并发限制用：每用户最多 N 个） */
    long countByOwnerIdAndStatusIn(UUID ownerId, List<AiTaskStatus> statuses);

    /** 该画布当前活跃任务数（并发限制用：每画布最多 M 个写入任务） */
    long countByBoardIdAndStatusIn(UUID boardId, List<AiTaskStatus> statuses);

    /** 同画布其他忙碌任务数（认领前校验，避免同画布并发执行） */
    long countByBoardIdAndStatusInAndIdNot(UUID boardId, List<AiTaskStatus> statuses, UUID id);

    /** 按状态查询任务 */
    List<AiTask> findByStatus(AiTaskStatus status);

    /** 按状态集合查询任务（启动/定时回收遗留活跃任务用） */
    List<AiTask> findByStatusIn(List<AiTaskStatus> statuses);

    /**
     * 原子认领排队任务：只有把 QUEUED 更新为 RUNNING 成功的消费者才能执行。
     * 重复投递时其他消费者更新 0 行，直接退出；同时消耗一次 attempt_count。
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :running,
                   t.lockedBy = :workerId,
                   t.attemptCount = t.attemptCount + 1,
                   t.startedAt = coalesce(t.startedAt, :now),
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = :lockExpiresAt,
                   t.progress = 3,
                   t.currentStep = :currentStep
             where t.id = :taskId
               and t.status = :queued
               and t.attemptCount < t.maxAttempts
            """)
    int claimQueued(@Param("taskId") UUID taskId,
            @Param("queued") AiTaskStatus queued,
            @Param("running") AiTaskStatus running,
            @Param("workerId") String workerId,
            @Param("now") Instant now,
            @Param("lockExpiresAt") Instant lockExpiresAt,
            @Param("currentStep") String currentStep);

    /** 中断请求：只改活跃任务；RUNNING 任务顺带续锁，避免正在响应的 worker 被提前回收 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.abortRequested = true,
                   t.status = case when t.status = :queued or t.status = :running then :aborting else t.status end,
                   t.lockExpiresAt = case when t.status = :running then :lockExpiresAt else t.lockExpiresAt end
             where t.id = :taskId
               and t.ownerId = :ownerId
               and t.status in :activeStatuses
            """)
    int requestAbort(@Param("taskId") UUID taskId,
            @Param("ownerId") UUID ownerId,
            @Param("queued") AiTaskStatus queued,
            @Param("running") AiTaskStatus running,
            @Param("aborting") AiTaskStatus aborting,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("lockExpiresAt") Instant lockExpiresAt);

    /** 心跳续约：只续自己持有的活跃任务锁 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = :expiresAt
             where t.id = :taskId
               and t.lockedBy = :workerId
               and t.status in :activeStatuses
            """)
    int renewLock(@Param("taskId") UUID taskId,
            @Param("workerId") String workerId,
            @Param("now") Instant now,
            @Param("expiresAt") Instant expiresAt,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses);

    /** 进度更新：只允许 RUNNING/ABORTING，终态不会被过期进度覆盖 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.progress = :progress,
                   t.currentStep = :currentStep,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = :expiresAt
             where t.id = :taskId
               and t.lockedBy = :workerId
               and t.status in :activeStatuses
            """)
    int updateProgressIfActive(@Param("taskId") UUID taskId,
            @Param("workerId") String workerId,
            @Param("progress") int progress,
            @Param("currentStep") String currentStep,
            @Param("now") Instant now,
            @Param("expiresAt") Instant expiresAt,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses);

    /** 成功：只允许当前 worker 把 RUNNING 改为 SUCCEEDED */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :succeeded,
                   t.progress = 100,
                   t.resultJson = :resultJson,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = null
             where t.id = :taskId
               and t.lockedBy = :workerId
               and t.status = :running
            """)
    int markSucceededByWorker(@Param("taskId") UUID taskId,
            @Param("workerId") String workerId,
            @Param("succeeded") AiTaskStatus succeeded,
            @Param("running") AiTaskStatus running,
            @Param("resultJson") String resultJson,
            @Param("now") Instant now);

    /** 失败：只允许锁持有者把活跃状态改为 FAILED */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :failed,
                   t.errorMessage = :errorMessage,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = null
             where t.id = :taskId
               and t.lockedBy = :workerId
               and t.status in :activeStatuses
            """)
    int markFailedByWorker(@Param("taskId") UUID taskId,
            @Param("workerId") String workerId,
            @Param("failed") AiTaskStatus failed,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("errorMessage") String errorMessage,
            @Param("now") Instant now);

    /** 中断终态：只允许锁持有者把活跃状态改为 ABORTED */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :aborted,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = null
             where t.id = :taskId
               and t.lockedBy = :workerId
               and t.status in :activeStatuses
            """)
    int markAbortedByWorker(@Param("taskId") UUID taskId,
            @Param("workerId") String workerId,
            @Param("aborted") AiTaskStatus aborted,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("now") Instant now);

    /** 排队阶段失败（入队失败 / 重试次数耗尽）：只允许 QUEUED → FAILED */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :failed,
                   t.errorMessage = :errorMessage,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now
             where t.id = :taskId
               and t.status = :queued
            """)
    int markFailedIfQueued(@Param("taskId") UUID taskId,
            @Param("queued") AiTaskStatus queued,
            @Param("failed") AiTaskStatus failed,
            @Param("errorMessage") String errorMessage,
            @Param("now") Instant now);

    /**
     * 回收器原子抢占僵尸任务：
     * 只抢占活跃状态中锁已过期/为空的，或 lockedBy 匹配本实例前缀的任务（重启后立即接管自己的锁）。
     * 多个实例同时回收时只有一个能把 lockedBy 改成自己的回收标识。
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.lockedBy = :reclaimerId,
                   t.lockExpiresAt = :claimExpiresAt
             where t.id = :taskId
               and t.status in :activeStatuses
               and (t.lockExpiresAt is null
                    or t.lockExpiresAt <= :now
                    or (:ownPattern is not null and t.lockedBy like :ownPattern))
            """)
    int claimForRecovery(@Param("taskId") UUID taskId,
            @Param("reclaimerId") String reclaimerId,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("now") Instant now,
            @Param("claimExpiresAt") Instant claimExpiresAt,
            @Param("ownPattern") String ownPattern);

    /** 回收器回退检查点后重新排队：保留 attempt_count，清空锁与进度 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :queued,
                   t.lockedBy = null,
                   t.lockExpiresAt = null,
                   t.progress = 0,
                   t.currentStep = null,
                   t.errorMessage = null,
                   t.abortRequested = false,
                   t.lastHeartbeatAt = :now
             where t.id = :taskId
               and t.lockedBy = :reclaimerId
               and t.status in :activeStatuses
            """)
    int requeueByReclaimer(@Param("taskId") UUID taskId,
            @Param("reclaimerId") String reclaimerId,
            @Param("queued") AiTaskStatus queued,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("now") Instant now);

    /** 回收器：重试次数耗尽或回退失败时落 FAILED（只允许回收标识仍匹配时更新） */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :failed,
                   t.errorMessage = :errorMessage,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = null
             where t.id = :taskId
               and t.lockedBy = :reclaimerId
               and t.status in :activeStatuses
            """)
    int markFailedByReclaimer(@Param("taskId") UUID taskId,
            @Param("reclaimerId") String reclaimerId,
            @Param("failed") AiTaskStatus failed,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("errorMessage") String errorMessage,
            @Param("now") Instant now);

    /** 回收器：中断请求或僵尸中断任务落 ABORTED */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiTask t
               set t.status = :aborted,
                   t.finishedAt = :now,
                   t.lastHeartbeatAt = :now,
                   t.lockExpiresAt = null
             where t.id = :taskId
               and t.lockedBy = :reclaimerId
               and t.status in :activeStatuses
            """)
    int markAbortedByReclaimer(@Param("taskId") UUID taskId,
            @Param("reclaimerId") String reclaimerId,
            @Param("aborted") AiTaskStatus aborted,
            @Param("activeStatuses") List<AiTaskStatus> activeStatuses,
            @Param("now") Instant now);
}
