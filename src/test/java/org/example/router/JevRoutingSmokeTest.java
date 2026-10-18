package org.example.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.agent.tool.QueryMetricsTools;
import org.example.config.IntentProperties;
import org.example.intent.DiagnosisScope;
import org.example.intent.DiagnosisScopeExtractor;
import org.example.intent.HttpJevClient;
import org.example.intent.IntentClassification;
import org.example.intent.IntentClassifier;
import org.example.intent.IntentType;
import org.example.service.AiOpsService;
import org.example.service.ChatService;
import org.example.service.DiagnosisOutcome;
import org.example.service.RagService;
import org.example.service.VectorSearchService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Jev 冒烟测试（临时验收用，非业务代码）。
 *
 * <p>目的：用<b>真实 Jev 请求</b>验证「意图分类 → 降级决策 → 路由分发」是否按预期工作。
 * 与 {@link ChatRouterTest} 的区别：后者的分类是 mock 的、只验证路由逻辑；
 * 本测试的分类走真实 {@link HttpJevClient} + {@link IntentClassifier}，观察真实 intent/confidence。</p>
 *
 * <p>下游三条链路（RagService / ChatService / AiOpsService / QueryMetricsTools）全部 mock，
 * 因此<b>不需要 DASHSCOPE_API_KEY</b>，也不会真正执行 RAG 生成或 ReAct/多 Agent 编排；
 * 真实的端到端执行在 /api/chat_stream 端到端测试中验证。</p>
 *
 * <p>安全：API Key 只从环境变量 {@code TYPESAFE_API_KEY} 读取，绝不打印、记录或写入报告文件。</p>
 *
 * <p>真实 Jev 请求总数 = 3（每条问题一次 route()），控制在 6 次以内。</p>
 *
 * <p>注意：这是「冒烟/连通性/决策」测试，<b>不是分类准确率评测</b>；
 * 准确率需更大规模的真实问题集离线评估。</p>
 */
@Disabled("手动诊断测试：会真实调用 Jev（消耗额度）。当前中文内容被 Jev 返回 451 区域封锁，" +
        "需在解决区域/语言问题后手动启用；默认不随 mvn test 运行。")
class JevRoutingSmokeTest {

    private static final Path REPORT = Paths.get("target", "jev-smoke-report.txt");

    private ChatRouter router;
    private RagService ragService;
    private ChatService chatService;
    private AiOpsService aiOpsService;
    private QueryMetricsTools queryMetricsTools;
    private DiagnosisScopeExtractor scopeExtractor;

    @BeforeEach
    void setUp() {
        String apiKey = System.getenv("TYPESAFE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：环境变量 TYPESAFE_API_KEY 未设置，无法进行真实 Jev 冒烟测试");

        IntentProperties props = new IntentProperties();
        props.setEnabled(true);
        props.setRoutingEnabled(true);          // 测试配置中开启正式路由
        props.setShadowMode(true);
        props.setApiKey(apiKey);                 // 仅注入，绝不打印
        props.setModel("jev-latest");
        props.setTimeoutMs(20000);               // 真实网络，放宽单次超时
        props.setRoutingTimeoutMs(20000);        // 放宽路由硬超时，避免误判为 timeout
        props.setLowConfidenceThreshold(0.5);
        props.setFallbackIntent("LIVE_QA");
        props.setFallbackOnLowConfidence(true);
        props.setClarifyDirectReply(true);
        props.setClarifyMessage("请补充更多信息（冒烟测试固定话术）。");

        ObjectMapper objectMapper = new ObjectMapper();
        HttpJevClient jevClient = new HttpJevClient(props, objectMapper);
        IntentClassifier classifier = new IntentClassifier(jevClient, props);

        // 下游全部 mock
        ragService = mock(RagService.class);
        chatService = mock(ChatService.class);
        aiOpsService = mock(AiOpsService.class);
        queryMetricsTools = mock(QueryMetricsTools.class);
        scopeExtractor = mock(DiagnosisScopeExtractor.class);

        // DOC_QA 分支：让 RagService 流式回调产出内容
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(2);
            cb.onSearchResults(List.<VectorSearchService.SearchResult>of());
            cb.onContentChunk("（mock RAG 答案）CPU 使用率过高的标准排查流程见运维手册。");
            cb.onComplete("（mock RAG 答案）CPU 使用率过高的标准排查流程见运维手册。", "");
            return null;
        }).when(ragService).queryStream(any(), any(), any());

        // DIAG_TASK 分支：让范围抽取与诊断返回成功
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":true,\"alerts\":[]}");
        when(scopeExtractor.extractKnownServicesFromAlerts(any())).thenReturn(Set.of());
        DiagnosisScope allScope = DiagnosisScope.allActiveAlerts("smoke:all");
        when(scopeExtractor.extract(any(), any())).thenReturn(allScope);
        try {
            when(aiOpsService.executeDiagnosisTask(any(), any(), any(), any(), any()))
                    .thenReturn(DiagnosisOutcome.success("（mock 诊断报告）全部活动告警已逐条排查。", null, allScope));
        } catch (Exception ignored) {
            // executeDiagnosisTask 声明 throws GraphRunnerException，stub 时需捕获
        }

        router = new ChatRouter(classifier, props, ragService, chatService,
                aiOpsService, scopeExtractor, queryMetricsTools);
    }

    @Test
    void smokeRealJevRouting() throws Exception {
        // 覆盖三类：文档问答 / 实时运维问答 / 复杂告警诊断
        String[][] cases = {
                {"DOC_QA", "文档里 CPU 使用率过高的标准排查流程是怎么写的？"},
                {"LIVE_QA", "现在有哪些活动告警？"},
                {"DIAG_TASK", "分析当前所有活动告警，逐条排查并生成完整根因报告。"},
        };

        StringBuilder sb = new StringBuilder();
        sb.append("==== 真实 Jev 路由冒烟测试 ====\n");
        int mismatch = 0;
        int failedCalls = 0;

        for (String[] c : cases) {
            String expected = c[0];
            String question = c[1];

            Mockito.clearInvocations(ragService, chatService, aiOpsService);
            AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
            RoutingResult result = router.route("smoke-" + expected, question, List.of(), sink);

            IntentClassification cls = result.getClassification();
            IntentType jevIntent = cls == null ? IntentType.UNKNOWN : cls.getIntent();
            double confidence = cls == null ? 0.0 : cls.getConfidence();
            boolean lowConf = cls != null && cls.isLowConfidence();
            boolean failed = cls != null && cls.isFailed();
            String failReason = cls == null ? "-" : cls.getFailureReason();
            String model = cls == null ? "-" : cls.getModel();
            long latency = cls == null ? -1 : cls.getLatencyMs();

            String dispatched = detectDispatchedChain();
            boolean match = expected.equals(jevIntent.name()) && !failed;
            if (failed) {
                failedCalls++;
            }
            if (!match) {
                mismatch++;
            }

            sb.append("----\n");
            sb.append("question      : ").append(question).append('\n');
            sb.append("expected      : ").append(expected).append('\n');
            sb.append("jevIntent     : ").append(jevIntent).append('\n');
            sb.append("confidence    : ").append(String.format("%.3f", confidence)).append('\n');
            sb.append("lowConfidence : ").append(lowConf).append('\n');
            sb.append("failed        : ").append(failed).append(" (reason=").append(failReason).append(")\n");
            sb.append("model         : ").append(model).append('\n');
            sb.append("latencyMs     : ").append(latency).append('\n');
            sb.append("routedIntent  : ").append(result.getRoutedIntent()).append('\n');
            sb.append("chain         : ").append(result.getChain()).append('\n');
            sb.append("degraded      : ").append(result.isDegraded()).append('\n');
            sb.append("reason        : ").append(result.getReason()).append('\n');
            sb.append("dispatchedTo  : ").append(dispatched).append('\n');
            sb.append("success       : ").append(result.isSuccess()).append('\n');
            sb.append("answerLen     : ").append(sink.getFullAnswer().length()).append('\n');
            sb.append("done          : ").append(sink.isDone()).append('\n');
            sb.append("matchExpected : ").append(match ? "YES" : "NO").append('\n');

            System.out.println("[SMOKE] " + expected + " -> jev=" + jevIntent
                    + " conf=" + String.format("%.3f", confidence)
                    + " routed=" + result.getRoutedIntent()
                    + " chain=" + result.getChain()
                    + " dispatched=" + dispatched
                    + " failed=" + failed
                    + " match=" + (match ? "YES" : "NO"));
        }

        sb.append("====\n");
        sb.append("totalCases    : ").append(cases.length).append('\n');
        sb.append("failedJevCalls: ").append(failedCalls).append('\n');
        sb.append("mismatch      : ").append(mismatch).append('\n');

        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

        // 冒烟测试不因分类与预期不符而失败（那是需要观察的结果，不是构建错误）；
        // 但若真实 Jev 调用本身失败（连通性/鉴权/schema 问题），必须让测试失败以暴露问题。
        if (failedCalls > 0) {
            throw new AssertionError("真实 Jev 调用失败 " + failedCalls + " 次，详见 " + REPORT.toAbsolutePath()
                    + "（可能是连通性/鉴权/请求或响应 schema 不匹配）");
        }
    }

    /** 通过已发生的 mock 调用，判断本次 route() 实际进入了哪条下游链路 */
    private String detectDispatchedChain() {
        boolean rag = wasCalled(ragService, "queryStream");
        boolean diag = wasCalled(aiOpsService, "executeDiagnosisTask");
        boolean react = wasCalled(chatService, "createDashScopeApi")
                || wasCalled(chatService, "createReactAgent");
        if (rag) return "RagService(DOC_QA)";
        if (diag) return "AiOpsService(DIAG_TASK)";
        if (react) return "ChatService/ReAct(LIVE_QA)";
        return "none(CLARIFY/FALLBACK-no-downstream)";
    }

    private static boolean wasCalled(Object mockObj, String methodName) {
        for (Invocation inv : Mockito.mockingDetails(mockObj).getInvocations()) {
            if (inv.getMethod().getName().equals(methodName)) {
                return true;
            }
        }
        return false;
    }
}
