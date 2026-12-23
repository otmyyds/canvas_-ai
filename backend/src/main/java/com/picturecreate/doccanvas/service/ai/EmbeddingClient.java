package com.picturecreate.doccanvas.service.ai;

import org.springframework.context.annotation.Profile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.picturecreate.doccanvas.config.EmbeddingProperties;

/**
 * 直接调用 OpenAI 兼容 embedding 接口。
 * 配置来自 app.ai.embedding.*（EmbeddingProperties）；失败一律抛出异常，
 * 由调用方（向量化 Stream 消费者）重试或把错误回报给用户，不再静默返回空列表。
 */
@Profile("!lite")
@Component
public class EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);

    /** embedding 单批最大条数 */
    private static final int MAX_BATCH = 10;

    private final RestClient restClient;
    private final String apiKey;
    private final String model;
    private final int dimensions;

    public EmbeddingClient(RestClient.Builder builder, EmbeddingProperties properties) {
        this.apiKey = properties.apiKey();
        this.model = properties.model();
        this.dimensions = properties.dimensions();
        this.restClient = builder
                .baseUrl(properties.baseUrl())
                .defaultHeader("Authorization", "Bearer " + (apiKey == null ? "" : apiKey))
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    public String embed(String text) {
        List<String> vectors = embedAll(List.of(text));
        return vectors.isEmpty() ? null : vectors.get(0);
    }

    @SuppressWarnings("unchecked")
    public List<String> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (apiKey == null || apiKey.isBlank() || apiKey.contains("placeholder")) {
            throw new IllegalStateException("embedding 未配置有效密钥");
        }
        List<String> allVectors = new ArrayList<>();
        for (int i = 0; i < texts.size(); i += MAX_BATCH) {
            int end = Math.min(i + MAX_BATCH, texts.size());
            List<String> batch = texts.subList(i, end);
            Map<String, Object> response;
            try {
                Map<String, Object> body = Map.of(
                        "model", model,
                        "input", batch,
                        "dimensions", dimensions,
                        "encoding_format", "float");
                response = restClient.post()
                        .uri("/embeddings")
                        .body(body)
                        .retrieve()
                        .body(Map.class);
            } catch (Exception exception) {
                log.warn("embedding 调用失败：{}", exception.getMessage());
                throw new IllegalStateException("embedding 调用失败：" + exception.getMessage(), exception);
            }
            if (response == null) {
                throw new IllegalStateException("embedding 响应为空");
            }
            List<Map<String, Object>> data = (List<Map<String, Object>>) response.get("data");
            if (data == null || data.size() != batch.size()) {
                throw new IllegalStateException("embedding 返回数量不一致：" + (data == null ? 0 : data.size())
                        + " vs " + batch.size());
            }
            List<Map<String, Object>> ordered = new ArrayList<>(data);
            ordered.sort(Comparator.comparingInt(item -> indexOf(item)));
            for (Map<String, Object> item : ordered) {
                Object raw = item.get("embedding");
                if (!(raw instanceof List<?> values) || values.isEmpty()) {
                    throw new IllegalStateException("embedding 响应缺少向量");
                }
                if (values.size() != dimensions) {
                    throw new IllegalStateException("embedding 维度不一致：期望 " + dimensions + "，实际 "
                            + values.size());
                }
                List<Number> numbers = new ArrayList<>(values.size());
                for (Object value : values) {
                    if (!(value instanceof Number number)) {
                        throw new IllegalStateException("embedding 向量包含非数值");
                    }
                    numbers.add(number);
                }
                allVectors.add(formatVector(numbers));
            }
            log.debug("嵌入完成: batch {}-{}/{}", i + 1, end, texts.size());
        }
        return allVectors;
    }

    private int indexOf(Map<String, Object> item) {
        Object index = item.get("index");
        return index instanceof Number number ? number.intValue() : 0;
    }

    private String formatVector(List<Number> values) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(values.get(i).doubleValue());
        }
        builder.append(']');
        return builder.toString();
    }
}
