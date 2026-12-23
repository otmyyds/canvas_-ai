package com.picturecreate.doccanvas.service.ai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 实例标识：持久化在数据目录 instance-id 文件里，重启后保持不变。
 * 用于区分「本实例上一次运行留下的任务锁」和「其他实例正在执行的任务锁」：
 * 启动回收可以立即接管本实例的旧锁，但只能等待过期后才能接管其他实例的锁。
 */
@Profile("!lite")
@Component
public class WorkerIdentity {

    private static final Logger log = LoggerFactory.getLogger(WorkerIdentity.class);

    private final String instanceId;

    public WorkerIdentity(@Value("${app.data-dir:./data}") String dataDir) {
        Path file = Paths.get(dataDir, "instance-id");
        this.instanceId = loadOrCreate(file);
        log.info("AI 任务实例标识：instanceId={}", instanceId);
    }

    public String instanceId() {
        return instanceId;
    }

    private String loadOrCreate(Path file) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            if (Files.exists(file)) {
                String saved = Files.readString(file, StandardCharsets.UTF_8).trim();
                try {
                    UUID.fromString(saved);
                    return saved;
                } catch (IllegalArgumentException ignored) {
                    log.warn("实例标识文件内容非法，将重新生成：{}", file);
                }
            }
            String generated = UUID.randomUUID().toString();
            Files.writeString(file, generated, StandardCharsets.UTF_8);
            return generated;
        } catch (IOException exception) {
            throw new IllegalStateException("读写实例标识失败：" + file, exception);
        }
    }
}
