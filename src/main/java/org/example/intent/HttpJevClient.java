package org.example.intent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.config.IntentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Jev /v1/systemone 的默认 HTTP 实现。
 *
 * <p>使用 JDK 内建 {@link HttpClient}，不引入额外依赖；请求头 Authorization 只承载 API Key，
 * 日志中不会打印任何请求头、请求体或响应体的原文，避免密钥与聊天内容泄漏。</p>
 *
 * <p>若测试或本地开发需要替换，直接在 Spring 上下文中提供另一个 {@link JevClient} Bean，
 * 并通过 {@code @Primary} 或 {@code @Qualifier} 覆盖即可。</p>
 */
@Component
public class HttpJevClient implements JevClient {

    private static final Logger logger = LoggerFactory.getLogger(HttpJevClient.class);

    private final IntentProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public HttpJevClient(IntentProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getTimeoutMs())))
                .build();
    }

    @Override
    public JevResponse systemOne(JevRequest request) throws JevClientException {
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            // 明确抛出，让上层归类为「配置缺失」而非「网络失败」；错误信息不含密钥内容
            throw new JevClientException("typesafe api key is not configured");
        }

        String url = properties.getBaseUrl() + properties.getEndpoint();
        byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(request);
        } catch (Exception e) {
            throw new JevClientException("failed to serialize jev request", e);
        }

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(500, properties.getTimeoutMs())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        HttpResponse<byte[]> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new JevClientException("jev request timeout", e);
        } catch (java.io.IOException e) {
            throw new JevClientException("jev io error: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JevClientException("jev request interrupted", e);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            // 只暴露状态码，不透传响应体，防止把上游错误里可能包含的敏感信息带回日志
            throw new JevClientException("jev http status " + status);
        }

        try {
            String json = new String(response.body(), StandardCharsets.UTF_8);
            return objectMapper.readValue(json, JevResponse.class);
        } catch (Exception e) {
            throw new JevClientException("failed to parse jev response", e);
        }
    }

    /** 便于诊断：只暴露 host，不打印 API Key */
    String describeEndpoint() {
        try {
            URI uri = URI.create(properties.getBaseUrl() + properties.getEndpoint());
            return uri.getHost() + uri.getPath();
        } catch (Exception e) {
            logger.debug("describeEndpoint failed", e);
            return "unknown";
        }
    }
}
