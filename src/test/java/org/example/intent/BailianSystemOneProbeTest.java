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
 * 百炼决策模型（TypeSafe System One 兼容）真实连通性 + 中文意图分类诊断（临时排障用，非业务代码）。
 *
 * <p>背景：api.typesafe.ai 直连对中文内容返回 451 区域封锁（边缘合规拦截，官方错误码表无 451）。
 * 改用阿里云百炼「决策模型」（北京节点，复用 DASHSCOPE_API_KEY，协议与 System One 兼容）。
 * 本测试用中文问题真实调用百炼，验证：</p>
 * <ol>
 *   <li>中文内容不再被 451 拦截（返回 200）；</li>
 *   <li>生产路径 {@link IntentClassifier#classify} 能正常解析百炼响应并归一化为项目内枚举；</li>
 *   <li>原始响应结构与现有 {@link JevResponse}（已 ignoreUnknown）兼容。</li>
 * </ol>
 *
 * <p>安全：API Key 仅从环境变量 DASHSCOPE_API_KEY 读取，绝不打印。</p>
 */
@Disabled("手动诊断测试：会真实调用百炼决策模型（消耗额度）。已验证中文三路意图分类正常（200，非 451），需复测时手动启用。")
class BailianSystemOneProbeTest {

    private static final String BASE_URL = System.getenv().getOrDefault(
            "INTENT_CLASSIFIER_BASE_URL", "https://ws-your-workspace.cn-beijing.maas.aliyuncs.com");
    private static final String ENDPOINT = "/compatible-mode/v1/systemone";
    private static final String MODEL = "decision-model-preview";

    private IntentProperties buildProps(String apiKey) {
        IntentProperties p = new IntentProperties();
        p.setEnabled(true);
        p.setApiKey(apiKey);
        p.setBaseUrl(BASE_URL);
        p.setEndpoint(ENDPOINT);
        p.setModel(MODEL);
        p.setTimeoutMs(20000);
        p.setLowConfidenceThreshold(0.5);
        p.setQuestionSnippetChars(500);
        p.setHistoryTurns(2);
        p.setHistorySnippetChars(200);
        return p;
    }

    @Test
    void probeBailianWithChineseQuestions() throws Exception {
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：DASHSCOPE_API_KEY 未设置");
        Assumptions.assumeTrue(!BASE_URL.contains("ws-your-workspace"), "跳过：INTENT_CLASSIFIER_BASE_URL 未设置");

        IntentProperties props = buildProps(apiKey);
        ObjectMapper om = new ObjectMapper();
        IntentClassifier classifier = new IntentClassifier(new HttpJevClient(props, om), props);

        // 三路各取一个代表性中文问题；expect 仅用于人工观察，不参与断言（准确率需专门评测集）
        String[][] cases = {
                {"DOC_QA", "文档里 CPU 使用率过高的标准排查流程是怎么写的？"},
                {"LIVE_QA", "现在有哪些活动告警？"},
                {"DIAG_TASK", "分析当前所有活动告警，逐条排查并生成完整根因报告。"},
        };

        int failed = 0;
        for (String[] c : cases) {
            IntentClassification r = classifier.classify(c[1], List.of());
            boolean ok = !r.isFailed() && r.getIntent() != IntentType.UNKNOWN;
            if (!ok) {
                failed++;
            }
            System.out.println("[BAILIAN] expect=" + c[0]
                    + " | q=" + c[1]
                    + " | intent=" + r.getIntent()
                    + " rawChoice=" + r.getRawChoice()
                    + " confidence=" + String.format("%.3f", r.getConfidence())
                    + " failed=" + r.isFailed()
                    + " reason=" + r.getFailureReason()
                    + " model=" + r.getModel()
                    + " latencyMs=" + r.getLatencyMs()
                    + " probs=" + r.getProbabilities());
        }

        // 额外 1 次：打印百炼原始响应，核对结构（HttpJevClient 在非 2xx 时会丢弃响应体）
        JevRequest req = classifier.buildRequest("现在有哪些活动告警？", List.of());
        byte[] body = om.writeValueAsBytes(req);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        HttpRequest hr = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + ENDPOINT))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> resp = http.send(hr, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String rb = resp.body() == null ? "" : resp.body();
        System.out.println("[BAILIAN-RAW] status=" + resp.statusCode());
        System.out.println("[BAILIAN-RAW] body="
                + (rb.length() > 1500 ? rb.substring(0, 1500) : rb).replace(apiKey, "***"));

        if (failed > 0) {
            throw new AssertionError("百炼中文意图分类有 " + failed + " 例 failed/UNKNOWN，详见上方 [BAILIAN] 日志");
        }
    }
}
