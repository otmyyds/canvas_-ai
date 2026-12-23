package com.picturecreate.doccanvas.common.async;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.redisson.api.StreamMessageId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;

import com.picturecreate.doccanvas.common.constant.AiTaskStreamConstants;
import com.picturecreate.doccanvas.infrastructure.redis.RedisService;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Redis Stream 消费者模板基类。
 * 将消费循环、ACK、重试、PEL 回收、NOGROUP 自愈与生命周期管理收敛到统一模板，子类仅关注业务处理逻辑。
 *
 * 启动时机：在 ApplicationReadyEvent 时才启动消费线程，且顺序排在启动回收器之后（@Order(100)），
 * 保证僵尸任务回收先于消费者认领新任务。
 */
public abstract class AbstractStreamConsumer<T> implements ApplicationListener<ApplicationReadyEvent>, Ordered {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    private final RedisService redisService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executorService;
    private List<String> consumerNames = List.of();

    protected AbstractStreamConsumer(RedisService redisService) {
        this.redisService = redisService;
    }

    @PostConstruct
    public void init() {
        int concurrency = Math.max(1, consumerConcurrency());
        String instanceId = UUID.randomUUID().toString().substring(0, 8);
        List<String> names = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            names.add(consumerPrefix() + instanceId + "-" + i);
        }
        this.consumerNames = List.copyOf(names);

        try {
            redisService.createStreamGroup(streamKey(), groupName());
        } catch (Exception e) {
            log.warn("创建消费者组时发生异常（可能已存在）：{}", e.getMessage());
        }

        this.executorService = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, threadName());
            t.setDaemon(true);
            return t;
        });
        log.info("{}消费者已初始化，等待应用就绪后启动：concurrency={} consumerNames={}", taskDisplayName(),
                concurrency, consumerNames);
    }

    /** 应用就绪后启动消费线程；启动回收器 @Order(0) 先于本消费者执行 */
    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (executorService == null || !running.compareAndSet(false, true)) {
            return;
        }
        int concurrency = consumerNames.size();
        for (int i = 0; i < concurrency; i++) {
            String consumerName = consumerNames.get(i);
            int index = i;
            executorService.submit(() -> {
                Thread.currentThread().setName(threadName() + "-" + index);
                consumeLoop(consumerName);
            });
        }
        log.info("{}消费者已启动：consumerNames={}", taskDisplayName(), consumerNames);
    }

    @Override
    public int getOrder() {
        return 100;
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (executorService != null) {
            executorService.shutdownNow();
        }
        log.info("{}消费者已关闭：consumerNames={}", taskDisplayName(), consumerNames);
    }

    private void consumeLoop(String consumerName) {
        long lastClaimAt = 0L;
        while (running.get()) {
            try {
                redisService.streamConsumeMessages(
                        streamKey(),
                        groupName(),
                        consumerName,
                        AiTaskStreamConstants.BATCH_SIZE,
                        AiTaskStreamConstants.POLL_INTERVAL_MS,
                        this::processMessage);
                // 周期性回收 PEL 中空闲过久的未确认消息（消费者崩溃/ACK 失败场景）
                long now = System.currentTimeMillis();
                if (now - lastClaimAt >= AiTaskStreamConstants.PEL_CLAIM_INTERVAL_MS) {
                    lastClaimAt = now;
                    redisService.streamAutoClaimMessages(
                            streamKey(),
                            groupName(),
                            consumerName,
                            AiTaskStreamConstants.PEL_MIN_IDLE_MS,
                            AiTaskStreamConstants.BATCH_SIZE,
                            this::processMessage);
                }
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    log.info("消费者线程被中断");
                    break;
                }
                if (isNoGroup(e)) {
                    // Redis 丢数据或消费者组被清理：重建消费者组后继续消费
                    log.warn("Stream 消费者组不存在，重建后继续消费：stream={} group={}", streamKey(), groupName());
                    redisService.createStreamGroup(streamKey(), groupName());
                    continue;
                }
                log.error("消费消息时发生错误：{}", e.getMessage(), e);
            }
        }
    }

    private boolean isNoGroup(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains("NOGROUP")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** 处理消息与重试机制 */
    private void processMessage(StreamMessageId messageId, Map<String, String> data) {
        T payload = parsePayload(messageId, data);
        if (payload == null) {
            ackMessage(messageId);
            return;
        }

        int retryCount = parseRetryCount(data);
        log.info("开始处理{}任务：{}, messageId={}, retryCount={}",
                taskDisplayName(), payloadIdentifier(payload), messageId, retryCount);

        try {
            markProcessing(payload);
            processBusiness(payload);
            markCompleted(payload);
            ackMessage(messageId);
            log.info("{}任务完成：{}", taskDisplayName(), payloadIdentifier(payload));
        } catch (Exception e) {
            log.error("{}任务失败：{}, error={}", taskDisplayName(), payloadIdentifier(payload), e.getMessage(), e);
            if (retryCount < AiTaskStreamConstants.MAX_RETRY_COUNT) {
                retryMessage(payload, retryCount + 1);
            } else {
                markFailed(payload, truncateError(
                        taskDisplayName() + "失败(已重试" + retryCount + "次)：" + e.getMessage()));
            }
            ackMessage(messageId);
        }
    }

    protected int parseRetryCount(Map<String, String> data) {
        try {
            return Integer.parseInt(data.getOrDefault(AiTaskStreamConstants.FIELD_RETRY_COUNT, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    protected String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 500 ? error.substring(0, 500) : error;
    }

    private void ackMessage(StreamMessageId messageId) {
        try {
            redisService.streamAck(streamKey(), groupName(), messageId);
        } catch (Exception e) {
            log.error("确认消息失败：messageId={}, error={}", messageId, e.getMessage(), e);
        }
    }

    protected RedisService redisService() {
        return redisService;
    }

    protected abstract String taskDisplayName();

    protected abstract String streamKey();

    protected abstract String groupName();

    protected abstract String consumerPrefix();

    /** 消费者循环数，默认单线程；多用户场景由子类按配置覆盖 */
    protected int consumerConcurrency() {
        return 1;
    }

    protected abstract String threadName();

    protected abstract T parsePayload(StreamMessageId messageId, Map<String, String> data);

    protected abstract String payloadIdentifier(T payload);

    /** 业务处理前标记（子类可空实现） */
    protected abstract void markProcessing(T payload);

    /** 业务处理逻辑 */
    protected abstract void processBusiness(T payload);

    /** 业务处理完成后标记（子类可空实现） */
    protected abstract void markCompleted(T payload);

    protected abstract void markFailed(T payload, String error);

    protected abstract void retryMessage(T payload, int retryCount);
}
