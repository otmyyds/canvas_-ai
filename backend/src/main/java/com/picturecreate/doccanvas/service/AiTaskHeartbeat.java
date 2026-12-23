package com.picturecreate.doccanvas.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.picturecreate.doccanvas.config.AppProperties;
import com.picturecreate.doccanvas.domain.AiTaskStatus;
import com.picturecreate.doccanvas.repository.AiTaskRepository;

/**
 * AI 任务锁心跳：独立线程按固定间隔为正在执行的任务续约 lock_expires_at。
 * 之前长模型调用/生图期间只有进度回调才续锁，可能被回收器误判为僵尸任务；
 * 心跳独立于业务线程后，只要进程存活且任务注册在活跃集合里，锁就不会过期。
 */
@Profile("!lite")
@Component
public class AiTaskHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(AiTaskHeartbeat.class);
    private static final List<AiTaskStatus> ACTIVE_STATUSES = List.of(AiTaskStatus.RUNNING, AiTaskStatus.ABORTING);

    private final AiTaskRepository taskRepository;
    private final AppProperties properties;
    private final Map<UUID, String> activeTasks = new ConcurrentHashMap<>();

    public AiTaskHeartbeat(AiTaskRepository taskRepository, AppProperties properties) {
        this.taskRepository = taskRepository;
        this.properties = properties;
    }

    /** 认领成功后登记；同一任务重复登记不会产生额外影响 */
    public void register(UUID taskId, String workerId) {
        activeTasks.put(taskId, workerId);
    }

    public void unregister(UUID taskId) {
        activeTasks.remove(taskId);
    }

    @Scheduled(fixedDelayString = "${app.ai.task.heartbeat-interval-ms:15000}")
    public void renewLocks() {
        if (activeTasks.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(properties.ai().task().lockTtlSeconds());
        for (Map.Entry<UUID, String> entry : activeTasks.entrySet()) {
            try {
                taskRepository.renewLock(entry.getKey(), entry.getValue(), now, expiresAt, ACTIVE_STATUSES);
            } catch (Exception exception) {
                log.warn("续约 AI 任务锁失败：taskId={} error={}", entry.getKey(), exception.getMessage());
            }
        }
    }

    /** 供测试断言活跃集合 */
    int activeCount() {
        return activeTasks.size();
    }
}
