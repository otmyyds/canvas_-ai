package com.picturecreate.doccanvas.service;

import org.springframework.context.annotation.Profile;

import java.time.Duration;
import java.util.UUID;

import org.springframework.stereotype.Component;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.infrastructure.redis.RedisService;
import com.picturecreate.doccanvas.repository.AiTaskRepository;
import com.picturecreate.doccanvas.service.ai.llm.TaskAbortedException;

/**
 * AI 任务取消检查：DB abort_requested 与 Redis cancel key 双重标记。
 * DB 是权威来源；Redis 只做快速标记，Redis 故障不能拖垮主流程。
 */
@Profile("!lite")
@Component
public class AiTaskCancellation {

    private static final Logger log = LoggerFactory.getLogger(AiTaskCancellation.class);

    private final AiTaskRepository taskRepository;
    private final RedisService redisService;

    public AiTaskCancellation(AiTaskRepository taskRepository, RedisService redisService) {
        this.taskRepository = taskRepository;
        this.redisService = redisService;
    }

    /** 中断接口写入取消标记；Redis 异常只记日志，DB abort_requested 仍能保证任务停止 */
    public void markCancelled(UUID taskId) {
        try {
            redisService.setString(cancelKey(taskId), "1", Duration.ofHours(1));
        } catch (Exception exception) {
            log.warn("写入 Redis 取消标记失败（DB 标记仍生效）：taskId={} error={}", taskId, exception.getMessage());
        }
    }

    /** 命中任一标记即抛 TaskAbortedException；优先读 DB，Redis 异常只降级为仅看 DB */
    public void assertNotCancelled(UUID taskId) {
        AiTask task = taskRepository.findById(taskId).orElseThrow();
        if (task.isAbortRequested()) {
            throw new TaskAbortedException();
        }
        String redisFlag = null;
        try {
            redisFlag = redisService.getString(cancelKey(taskId));
        } catch (Exception exception) {
            log.warn("读取 Redis 取消标记失败，按 DB 标记判断：taskId={} error={}", taskId, exception.getMessage());
        }
        if ("1".equals(redisFlag)) {
            throw new TaskAbortedException();
        }
    }

    private String cancelKey(UUID taskId) {
        return "ai-task:cancel:%s".formatted(taskId);
    }
}
