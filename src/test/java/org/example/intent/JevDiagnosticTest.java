package org.example.intent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.config.IntentProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 真实 Jev 诊断测试（临时排障用，非业务代码）。
 *
 * <p>背景：冒烟测试中，生产请求（{@link IntentClassifier#buildRequest}）被 Jev 拒绝（HTTP 451），
 * 而官方文档示例请求返回 200。{@link HttpJevClient} 在非 2xx 时只保留状态码、丢弃响应体，
 * 因此这里复刻「生产完全一致的请求」并打印完整状态码 + 响应头 + 响应体，定位被拒原因。</p>
 *
 * <p>安全：API Key 仅从环境变量读取，绝不打印。</p>
 */
@Disabled("手动诊断测试：会真实调用 Jev（消耗额度）。用于定位 451 区域封锁，默认不随 mvn test 运行。")
class JevDiagnosticTest {

    @Test
    void diagnoseRealJevRejection() throws Exception {
        String apiKey = System.getenv("TYPESAFE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：TYPESAFE_API_KEY 未设置");

        IntentProperties props = new IntentProperties();
        props.setEnabled(true);
        props.setApiKey(apiKey);
        props.setModel("jev-latest");
        props.setTimeoutMs(20000);
        props.setLowConfidenceThreshold(0.5);
        props.setQuestionSnippetChars(500);
        props.setHistoryTurns(2);
        props.setHistorySnippetChars(200);

        ObjectMapper om = new ObjectMapper();
        // 用生产同款构造逻辑生成请求体（中文问题，无历史）
        IntentClassifier classifier = new IntentClassifier(new HttpJevClient(props, om), props);
        JevRequest req = classifier.buildRequest("现在有哪些活动告警？", List.of());
        byte[] body = om.writeValueAsBytes(req);

        System.out.println("[DIAG] request body bytes=" + body.length);
        System.out.println("[DIAG] request json=" + new String(body, StandardCharsets.UTF_8));

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest http = HttpRequest.newBuilder()
                .uri(URI.create(props.getBaseUrl() + props.getEndpoint()))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        HttpResponse<byte[]> resp = client.send(http, HttpResponse.BodyHandlers.ofByteArray());
        String respBody = new String(resp.body(), StandardCharsets.UTF_8);

        System.out.println("[DIAG] ===== PROD-REQUEST RESULT =====");
        System.out.println("[DIAG] status=" + resp.statusCode());
        resp.headers().map().forEach((k, v) -> System.out.println("[DIAG] hdr " + k + ": " + v));
        System.out.println("[DIAG] body=" + (respBody.length() > 1500 ? respBody.substring(0, 1500) : respBody));
    }

    /**
     * 隔离测试：英文 instructions/criteria + 中文 current_question。
     * 200 -> 仅中文提示词触发 451，最省修复=静态提示词改英文（保留中文问题）。
     * 451 -> 中文问题本身被边缘拦截，需翻译问题或改走网关。
     */
    @Test
    void mixedLanguageProbe() throws Exception {
        String apiKey = System.getenv("TYPESAFE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：TYPESAFE_API_KEY 未设置");

        String json = "{"
                + "\"state\":{\"current_question\":\"现在有哪些活动告警？\"},"
                + "\"model\":\"jev-latest\","
                + "\"questions\":{\"intent\":{"
                + "\"type\":\"choice\","
                + "\"instructions\":\"Classify the operator intent into exactly one category.\","
                + "\"criteria\":{"
                + "\"DOC_QA\":\"Asks how documented concepts, procedures or standards work.\","
                + "\"LIVE_QA\":\"Asks about current live metrics, alerts or logs.\","
                + "\"DIAG_TASK\":\"Requests multi-step root-cause diagnosis or a report.\","
                + "\"CLARIFY\":\"Too vague to determine intent.\""
                + "}}}}";

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("https://api.typesafe.ai/v1/systemone"))
                .timeout(Duration.ofSeconds(45))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.getBytes(StandardCharsets.UTF_8)))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        System.out.println("[MIXED] status=" + response.statusCode());
        System.out.println("[MIXED] body=" + (response.body() == null ? "" : response.body().replace(apiKey, "***")));
    }
}
