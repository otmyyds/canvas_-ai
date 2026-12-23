package com.picturecreate.doccanvas.service.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.picturecreate.doccanvas.config.EmbeddingProperties;

@DisplayName("EmbeddingClient 配置与失败处理")
class EmbeddingClientTest {

    private static final EmbeddingProperties PROPERTIES = new EmbeddingProperties(
            "sk-test", "https://embed.example.com", "text-embedding-v4", 2);

    @Test
    @DisplayName("缺少密钥时明确抛错，不再静默返回空列表")
    void missingApiKeyThrows() {
        EmbeddingClient client = new EmbeddingClient(RestClient.builder(),
                new EmbeddingProperties(" ", "https://embed.example.com", "text-embedding-v4", 2));
        assertThatThrownBy(() -> client.embedAll(List.of("hello")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置有效密钥");
    }

    @Test
    @DisplayName("成功响应按 index 排序并校验维度")
    void parsesAndOrdersByIndex() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://embed.example.com/embeddings"))
                .andRespond(withSuccess("""
                        {"data":[
                          {"index":1,"embedding":[0.3,0.4]},
                          {"index":0,"embedding":[0.1,0.2]}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        EmbeddingClient client = new EmbeddingClient(builder, PROPERTIES);

        List<String> vectors = client.embedAll(List.of("a", "b"));
        assertThat(vectors).containsExactly("[0.1,0.2]", "[0.3,0.4]");
        server.verify();
    }

    @Test
    @DisplayName("HTTP 错误、数量不一致、维度不一致都抛出异常触发重试")
    void failureCasesThrow() {
        RestClient.Builder errorBuilder = RestClient.builder();
        MockRestServiceServer errorServer = MockRestServiceServer.bindTo(errorBuilder).build();
        errorServer.expect(requestTo("https://embed.example.com/embeddings")).andRespond(withServerError());
        EmbeddingClient errorClient = new EmbeddingClient(errorBuilder, PROPERTIES);
        assertThatThrownBy(() -> errorClient.embed("a"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding 调用失败");

        RestClient.Builder countBuilder = RestClient.builder();
        MockRestServiceServer countServer = MockRestServiceServer.bindTo(countBuilder).build();
        countServer.expect(requestTo("https://embed.example.com/embeddings"))
                .andRespond(withSuccess("""
                        {"data":[{"index":0,"embedding":[0.1,0.2]}]}
                        """, MediaType.APPLICATION_JSON));
        EmbeddingClient countClient = new EmbeddingClient(countBuilder, PROPERTIES);
        assertThatThrownBy(() -> countClient.embedAll(List.of("a", "b")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("返回数量不一致");

        RestClient.Builder dimBuilder = RestClient.builder();
        MockRestServiceServer dimServer = MockRestServiceServer.bindTo(dimBuilder).build();
        dimServer.expect(requestTo("https://embed.example.com/embeddings"))
                .andRespond(withSuccess("""
                        {"data":[{"index":0,"embedding":[0.1,0.2,0.3]}]}
                        """, MediaType.APPLICATION_JSON));
        EmbeddingClient dimClient = new EmbeddingClient(dimBuilder, PROPERTIES);
        assertThatThrownBy(() -> dimClient.embed("a"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度不一致");
    }
}
