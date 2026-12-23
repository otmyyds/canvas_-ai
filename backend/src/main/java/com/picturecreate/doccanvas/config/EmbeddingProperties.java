package com.picturecreate.doccanvas.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 向量化配置，对应 application.yml 的 app.ai.embedding.*。
 * 键名集中在这里，避免 Environment 字符串读错配置键导致环境变量不生效。
 */
@ConfigurationProperties(prefix = "app.ai.embedding")
public record EmbeddingProperties(String apiKey, String baseUrl, String model, int dimensions) {
}
