package org.example.router;

import org.example.agent.tool.QueryMetricsTools;
import org.example.config.IntentProperties;
import org.example.intent.DiagnosisScope;
import org.example.intent.DiagnosisScopeExtractor;
import org.example.intent.IntentClassification;
import org.example.intent.IntentClassifier;
import org.example.intent.IntentType;
import org.example.service.AiOpsService;
import org.example.service.ChatService;
import org.example.service.DiagnosisOutcome;
import org.example.service.RagService;
import org.example.service.VectorSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 统一聊天路由器集成测试。
 *
 * <p>验证目标（不依赖真实 Jev / DashScope / Prometheus，全部使用 Mock）：</p>
 * <ul>
 *   <li>DOC_QA 进入 RagService，<b>不会</b>进入 ReAct 链路；</li>
 *   <li>DIAG_TASK 进入计划驱动诊断，<b>不会</b>落回普通问答（ReAct）；</li>
 *   <li>指定服务无匹配告警时明确反馈，<b>不得</b>悄悄扩大为全量告警；</li>
 *   <li>诊断范围无法抽取时转 CLARIFY，不猜测范围、不默认全量；</li>
 *   <li>Jev 失败 / 超时 / UNKNOWN / 低置信度 / CLARIFY 的降级决策符合配置。</li>
 * </ul>
 *
 * <p>注意：本测试使用「假 Jev 返回值」验证的是<b>路由与降级逻辑</b>，
 * 不是真实分类准确率评测；分类准确率必须用真实 Jev 问题集离线评估。</p>
 */
class ChatRouterTest {

    private IntentClassifier classifier;
    private IntentProperties properties;
    private RagService ragService;
    private ChatService chatService;
    private AiOpsService aiOpsService;
    private DiagnosisScopeExtractor scopeExtractor;
    private QueryMetricsTools queryMetricsTools;
    private ChatRouter router;

    @BeforeEach
    void setUp() {
        classifier = mock(IntentClassifier.class);
        ragService = mock(RagService.class);
        chatService = mock(ChatService.class);
        aiOpsService = mock(AiOpsService.class);
        scopeExtractor = mock(DiagnosisScopeExtractor.class);
        queryMetricsTools = mock(QueryMetricsTools.class);

        properties = new IntentProperties();
        properties.setEnabled(true);
        properties.setRoutingEnabled(true);
        properties.setRoutingTimeoutMs(2000);
        properties.setFallbackIntent("LIVE_QA");
        properties.setFallbackOnLowConfidence(true);
        properties.setClarifyDirectReply(true);
        properties.setLowConfidenceThreshold(0.5);
        properties.setClarifyMessage("请补充更多信息。");

        router = new ChatRouter(classifier, properties, ragService, chatService,
                aiOpsService, scopeExtractor, queryMetricsTools);
    }

    // ==================== 降级决策（resolveIntent）====================

    @Test
    void resolveIntentShouldRouteDocQaDirectly() {
        ChatRouter.ResolvedIntent r = router.resolveIntent(classification(IntentType.DOC_QA, 0.9, false));
        assertEquals(IntentType.DOC_QA, r.intent);
        assertEquals(RoutingResult.Chain.DOC_QA, r.chain);
        assertFalse(r.degraded);
    }

    @Test
    void resolveIntentShouldFallbackWhenJevFailed() {
        IntentClassification failed = IntentClassification.builder()
                .intent(IntentType.UNKNOWN)
                .failed(true)
                .failureReason("jev request timeout")
                .build();
        ChatRouter.ResolvedIntent r = router.resolveIntent(failed);
        assertEquals(IntentType.LIVE_QA, r.intent, "Jev 失败必须降级到 fallbackIntent");
        assertEquals(RoutingResult.Chain.FALLBACK, r.chain);
        assertTrue(r.degraded);
    }

    @Test
    void resolveIntentShouldFallbackOnLowConfidenceWhenConfigured() {
        ChatRouter.ResolvedIntent r = router.resolveIntent(classification(IntentType.DIAG_TASK, 0.2, true));
        assertEquals(IntentType.LIVE_QA, r.intent, "低置信度且开启降级时必须回退");
        assertTrue(r.degraded);

        // 关闭低置信度降级后，应按模型返回的 intent 路由
        properties.setFallbackOnLowConfidence(false);
        ChatRouter.ResolvedIntent r2 = router.resolveIntent(classification(IntentType.DIAG_TASK, 0.2, true));
        assertEquals(IntentType.DIAG_TASK, r2.intent);
        assertFalse(r2.degraded);
    }

    @Test
    void resolveIntentShouldHandleClarifyAccordingToConfig() {
        // clarifyDirectReply=true → 直接澄清
        ChatRouter.ResolvedIntent direct = router.resolveIntent(classification(IntentType.CLARIFY, 0.9, false));
        assertEquals(RoutingResult.Chain.CLARIFY, direct.chain);

        // clarifyDirectReply=false → 降级到 fallback
        properties.setClarifyDirectReply(false);
        ChatRouter.ResolvedIntent degraded = router.resolveIntent(classification(IntentType.CLARIFY, 0.9, false));
        assertEquals(IntentType.LIVE_QA, degraded.intent);
        assertTrue(degraded.degraded);
    }

    // ==================== 路由分发（route）====================

    @Test
    void docQaShouldGoToRagAndNeverEnterReact() throws Exception {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DOC_QA, 0.93, false));
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(2);
            cb.onSearchResults(List.<VectorSearchService.SearchResult>of());
            cb.onContentChunk("PAY_042 表示支付网关超时。");
            cb.onComplete("PAY_042 表示支付网关超时。", "");
            return null;
        }).when(ragService).queryStream(any(), any(), any());

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-doc", "文档里 PAY_042 是什么意思？", List.of(), sink);

        assertEquals(RoutingResult.Chain.DOC_QA, result.getChain());
        assertTrue(result.isSuccess());
        assertEquals("PAY_042 表示支付网关超时。", sink.getFullAnswer());
        assertTrue(sink.isDone());

        // 核心断言：文档问题绝不进入 ReAct 链路
        verify(ragService).queryStream(any(), any(), any());
        verify(chatService, never()).createReactAgent(any(), any());
        verify(aiOpsService, never()).executeDiagnosisTask(any(), any(), any(), any(), any());
    }

    /**
     * 回归：检索为空时 RagService 只通过 onComplete 返回提示语（不走 onContentChunk），
     * runDocQa 必须把该提示语补发给前端，不能出现空回答。
     */
    @Test
    void docQaWithNoRetrievalShouldEmitFallbackMessageInsteadOfEmptyAnswer() {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DOC_QA, 0.9, false));
        String fallback = "抱歉，我在知识库中没有找到相关信息来回答您的问题。";
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(2);
            cb.onSearchResults(List.<VectorSearchService.SearchResult>of());
            // 模拟 RagService 检索为空分支：只调 onComplete，不调 onContentChunk
            cb.onComplete(fallback, "");
            return null;
        }).when(ragService).queryStream(any(), any(), any());

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-doc-empty", "文档里 XYZ_999 是什么意思？", List.of(), sink);

        assertEquals(RoutingResult.Chain.DOC_QA, result.getChain());
        assertTrue(result.isSuccess());
        assertFalse(sink.getFullAnswer().isEmpty(), "检索为空时不能返回空回答");
        assertEquals(fallback, sink.getFullAnswer());
        assertEquals(fallback, result.getFullAnswer(), "会话历史也不应存入空答案");
        assertTrue(sink.isDone());
    }

    @Test
    void diagTaskShouldGoToDiagnosisAndNeverFallBackToReact() throws Exception {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DIAG_TASK, 0.95, false));
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":true,\"alerts\":[]}");
        when(scopeExtractor.extractKnownServicesFromAlerts(any())).thenReturn(Set.of());
        DiagnosisScope allScope = DiagnosisScope.allActiveAlerts("keyword:all");
        when(scopeExtractor.extract(any(), any())).thenReturn(allScope);
        when(aiOpsService.executeDiagnosisTask(any(), any(), any(), any(), any()))
                .thenReturn(DiagnosisOutcome.success("# 告警分析报告\n\n全部告警已逐条排查。", null, allScope));

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-diag", "分析当前所有活动告警，逐条排查并生成报告。", List.of(), sink);

        assertEquals(RoutingResult.Chain.DIAG_TASK, result.getChain());
        assertTrue(result.isSuccess());
        assertTrue(sink.getFullAnswer().contains("告警分析报告"));

        // 核心断言：完整诊断任务绝不落回普通问答（ReAct）
        verify(aiOpsService).executeDiagnosisTask(any(), any(), any(), any(), any());
        verify(chatService, never()).createReactAgent(any(), any());
        verify(ragService, never()).queryStream(any(), any(), any());
    }

    @Test
    void diagTaskForSpecificServiceWithoutAlertsShouldNotExpandToAll() throws Exception {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DIAG_TASK, 0.91, false));
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":true,\"alerts\":[]}");
        when(scopeExtractor.extractKnownServicesFromAlerts(any())).thenReturn(Set.of("payment-service"));

        DiagnosisScope specific = DiagnosisScope.specificService("payment-service", "service-list-match");
        when(scopeExtractor.extract(any(), any())).thenReturn(specific);

        String noAlertReport = "服务 payment-service 当前没有活动告警。本次分析未扩大到其它服务或全量告警。";
        when(aiOpsService.executeDiagnosisTask(any(), any(), any(), any(), any()))
                .thenReturn(DiagnosisOutcome.noMatchingAlerts(noAlertReport, specific));

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-specific", "检查一下 payment-service 的当前告警并出报告。", List.of(), sink);

        assertEquals(RoutingResult.Chain.DIAG_TASK, result.getChain());
        assertTrue(result.isSuccess());
        assertEquals("no matching alerts", result.getReason());
        assertTrue(sink.getFullAnswer().contains("没有活动告警"));
        assertTrue(sink.getFullAnswer().contains("未扩大"), "必须明确反馈未扩散到全量");

        // 核心断言：传给诊断的 scope 仍是「指定服务」，没有被悄悄改成全量
        ArgumentCaptor<DiagnosisScope> captor = ArgumentCaptor.forClass(DiagnosisScope.class);
        verify(aiOpsService).executeDiagnosisTask(any(), any(), captor.capture(), any(), any());
        assertTrue(captor.getValue().isSpecificService());
        assertEquals("payment-service", captor.getValue().getServiceName());
        verify(chatService, never()).createReactAgent(any(), any());
    }

    @Test
    void diagTaskWithUnextractableScopeShouldDegradeToClarify() throws Exception {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DIAG_TASK, 0.88, false));
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":true,\"alerts\":[]}");
        when(scopeExtractor.extractKnownServicesFromAlerts(any())).thenReturn(Set.of());
        // 范围无法可靠抽取
        when(scopeExtractor.extract(any(), any())).thenReturn(null);

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-unclear", "帮我把那个问题彻底排查一下并出报告。", List.of(), sink);

        assertEquals(RoutingResult.Chain.CLARIFY, result.getChain());
        assertEquals(IntentType.CLARIFY, result.getRoutedIntent());
        assertTrue(result.isDegraded());
        assertEquals("请补充更多信息。", sink.getFullAnswer());

        // 范围不明确时绝不启动诊断，也不猜测全量
        verify(aiOpsService, never()).executeDiagnosisTask(any(), any(), any(), any(), any());
        verify(chatService, never()).createReactAgent(any(), any());
    }

    @Test
    void diagTaskShouldQueryAlertsOnceAndPassPrewarmedSeed() throws Exception {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.DIAG_TASK, 0.95, false));
        String rawAlerts = "{\"success\":true,\"alerts\":[{\"alert_name\":\"HighCPUUsage\"}]}";
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn(rawAlerts);
        when(scopeExtractor.extractKnownServicesFromAlerts(any())).thenReturn(Set.of("payment-service"));
        DiagnosisScope allScope = DiagnosisScope.allActiveAlerts("keyword:all");
        when(scopeExtractor.extract(any(), any())).thenReturn(allScope);
        when(aiOpsService.executeDiagnosisTask(any(), any(), any(), any(), any()))
                .thenReturn(DiagnosisOutcome.success("# 告警分析报告", null, allScope));

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        router.route("s-seed", "分析当前所有活动告警，逐条排查并生成报告。", List.of(), sink);

        // 路由阶段只查一次 Prometheus，并把原始告警 JSON 作为缓存种子透传给诊断，
        // 使 Planner 首次 queryPrometheusAlerts 直接命中缓存，消除重复查询
        verify(queryMetricsTools, times(1)).queryPrometheusAlerts();
        ArgumentCaptor<String> seedCaptor = ArgumentCaptor.forClass(String.class);
        verify(aiOpsService).executeDiagnosisTask(any(), any(), any(), any(), seedCaptor.capture());
        assertEquals(rawAlerts, seedCaptor.getValue(), "路由查到的告警必须作为种子透传给诊断");
    }

    @Test
    void clarifyShouldReturnFixedMessageWithoutCallingLlm() {
        when(classifier.classify(any(), any())).thenReturn(classification(IntentType.CLARIFY, 0.8, false));

        AccumulatingChatStreamSink sink = new AccumulatingChatStreamSink();
        RoutingResult result = router.route("s-clarify", "帮我处理一下那个问题。", List.of(), sink);

        assertEquals(RoutingResult.Chain.CLARIFY, result.getChain());
        assertEquals("请补充更多信息。", sink.getFullAnswer());
        verify(chatService, never()).createReactAgent(any(), any());
        verify(ragService, never()).queryStream(any(), any(), any());
    }

    @Test
    void routingShouldNotBeActiveWhenDisabled() {
        properties.setRoutingEnabled(false);
        assertFalse(router.isRoutingActive());
        properties.setRoutingEnabled(true);
        properties.setEnabled(false);
        assertFalse(router.isRoutingActive());
    }

    // ==================== 辅助 ====================

    private static IntentClassification classification(IntentType intent, double confidence, boolean lowConfidence) {
        return IntentClassification.builder()
                .intent(intent)
                .rawChoice(intent.name())
                .confidence(confidence)
                .lowConfidence(lowConfidence)
                .failed(false)
                .model("jev-test")
                .build();
    }
}
