package org.example.intent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.config.IntentProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图分类真实评测（简单版）。
 *
 * <p>标注集 {@code src/test/resources/intent-eval-cases.csv}（expected,question）逐条真实调用
 * 生产同款分类链路（百炼 System One 兼容网关 + {@link IntentClassifier}），输出：</p>
 * <ul>
 *   <li>逐条明细：期望/实际/置信度/耗时/是否低置信；</li>
 *   <li>总体准确率与各类意图的 precision/recall；</li>
 *   <li>混淆矩阵（行=期望，列=实际，FAILED 单列）；</li>
 *   <li>分类耗时 P50/P95。</li>
 * </ul>
 *
 * <p>运行方式（双门控，默认 mvn test 不消耗额度）：</p>
 * <pre>mvn test -Dtest=IntentClassificationEvalTest -Deval.intent=true</pre>
 * 且环境变量 DASHSCOPE_API_KEY 已设置；任一条件不满足则跳过（assumption failed）。
 *
 * <p>断言口径：调用级失败（failed/UNKNOWN）必须为 0，否则视为网关或协议问题；
 * 准确率回归下限 85%（首轮实测 95.8%，留出个别用例波动的余量）。</p>
 *
 * <p>安全：API Key 仅从环境变量读取，绝不打印。</p>
 */
class IntentClassificationEvalTest {

    /** 与 application.yml intent.classifier 生产配置保持一致（从环境变量读取业务空间地址） */
    private static final String BASE_URL = System.getenv().getOrDefault(
            "INTENT_CLASSIFIER_BASE_URL", "https://ws-your-workspace.cn-beijing.maas.aliyuncs.com");
    private static final String ENDPOINT = "/compatible-mode/v1/systemone";
    private static final String MODEL = "decision-model-preview";

    private static final List<String> LABELS = List.of("DOC_QA", "LIVE_QA", "DIAG_TASK", "CLARIFY");
    private static final List<String> COLUMNS = List.of("DOC_QA", "LIVE_QA", "DIAG_TASK", "CLARIFY", "FAILED");

    @Test
    void evaluateOnLabeledCases() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("eval.intent"),
                "跳过：真实评测需显式开启，运行 mvn test -Dtest=IntentClassificationEvalTest -Deval.intent=true");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "跳过：DASHSCOPE_API_KEY 未设置");
        Assumptions.assumeTrue(!BASE_URL.contains("ws-your-workspace"), "跳过：INTENT_CLASSIFIER_BASE_URL 未设置");

        IntentProperties props = new IntentProperties();
        props.setEnabled(true);
        props.setApiKey(apiKey);
        props.setBaseUrl(BASE_URL);
        props.setEndpoint(ENDPOINT);
        props.setModel(MODEL);
        props.setTimeoutMs(20000);
        props.setLowConfidenceThreshold(0.5);
        props.setQuestionSnippetChars(500);
        props.setHistoryTurns(2);
        props.setHistorySnippetChars(200);
        IntentClassifier classifier = new IntentClassifier(new HttpJevClient(props, new ObjectMapper()), props);

        List<String[]> cases = loadCases();
        Assumptions.assumeTrue(!cases.isEmpty(), "跳过：标注集为空");

        Map<String, Map<String, Integer>> confusion = new LinkedHashMap<>();
        for (String label : LABELS) {
            Map<String, Integer> row = new LinkedHashMap<>();
            for (String col : COLUMNS) {
                row.put(col, 0);
            }
            confusion.put(label, row);
        }
        List<Long> latencies = new ArrayList<>();
        int correct = 0;
        int failedCalls = 0;
        int lowConf = 0;

        System.out.println("[EVAL] ===== 逐条明细 =====");
        for (String[] c : cases) {
            IntentClassification r = classifier.classify(c[1], List.of());
            String actual = (r.isFailed() || r.getIntent() == IntentType.UNKNOWN)
                    ? "FAILED" : r.getIntent().name();
            if ("FAILED".equals(actual)) {
                failedCalls++;
            } else if (actual.equals(c[0])) {
                correct++;
            }
            if (r.isLowConfidence()) {
                lowConf++;
            }
            latencies.add(r.getLatencyMs());
            confusion.get(c[0]).merge(actual, 1, Integer::sum);
            System.out.printf("[EVAL] expect=%-9s actual=%-9s conf=%.3f low=%s latency=%4dms q=%s%n",
                    c[0], actual, r.getConfidence(), r.isLowConfidence(), r.getLatencyMs(), c[1]);
            Thread.sleep(150); // 简单限速，避免触发网关限流
        }

        int total = cases.size();
        double accuracy = (double) correct / total;
        System.out.println("[EVAL] ===== 汇总 =====");
        System.out.printf("[EVAL] total=%d correct=%d accuracy=%.1f%% lowConfidence=%d failedCalls=%d%n",
                total, correct, accuracy * 100, lowConf, failedCalls);
        System.out.println("[EVAL] per-intent precision/recall:");
        for (String label : LABELS) {
            int tp = confusion.get(label).get(label);
            int rowSum = confusion.get(label).values().stream().mapToInt(Integer::intValue).sum();
            int colSum = 0;
            for (String l : LABELS) {
                colSum += confusion.get(l).get(label);
            }
            double recall = rowSum == 0 ? 0 : (double) tp / rowSum;
            double precision = colSum == 0 ? 0 : (double) tp / colSum;
            System.out.printf("[EVAL]   %-9s precision=%.1f%% recall=%.1f%% (tp=%d, expected=%d, predicted=%d)%n",
                    label, precision * 100, recall * 100, tp, rowSum, colSum);
        }
        System.out.println("[EVAL] confusion matrix (rows=expected, cols=actual):");
        StringBuilder header = new StringBuilder("[EVAL]   %-9s".formatted(""));
        for (String col : COLUMNS) {
            header.append(String.format("%-9s", col));
        }
        System.out.println(header);
        for (String label : LABELS) {
            StringBuilder line = new StringBuilder(String.format("[EVAL]   %-9s", label));
            for (String col : COLUMNS) {
                line.append(String.format("%-9d", confusion.get(label).get(col)));
            }
            System.out.println(line);
        }
        List<Long> sorted = new ArrayList<>(latencies);
        sorted.sort(Long::compare);
        System.out.printf("[EVAL] latency P50=%dms P95=%dms%n",
                percentile(sorted, 0.50), percentile(sorted, 0.95));

        assertEquals(0, failedCalls, "存在调用级失败（failed/UNKNOWN），先排查网关/协议，见上方明细");
        assertTrue(accuracy >= 0.85,
                "准确率低于回归下限 85%（首轮实测 95.8%）；若提示词/网关/模型变更导致退化，见上方明细与混淆矩阵");
    }

    private static long percentile(List<Long> sortedAsc, double p) {
        if (sortedAsc.isEmpty()) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sortedAsc.size()) - 1;
        return sortedAsc.get(Math.max(0, Math.min(sortedAsc.size() - 1, idx)));
    }

    private static List<String[]> loadCases() throws Exception {
        List<String[]> cases = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                IntentClassificationEvalTest.class.getResourceAsStream("/intent-eval-cases.csv"),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int comma = trimmed.indexOf(',');
                if (comma <= 0 || comma == trimmed.length() - 1) {
                    continue;
                }
                cases.add(new String[]{trimmed.substring(0, comma).trim(), trimmed.substring(comma + 1).trim()});
            }
        }
        return cases;
    }
}
