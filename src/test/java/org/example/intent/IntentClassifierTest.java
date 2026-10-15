package org.example.intent;

import org.example.config.IntentProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图分类器单元测试。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>4 类典型问题（DOC_QA / LIVE_QA / DIAG_TASK / CLARIFY）的分类映射；</li>
 *   <li>依赖上一轮语境的追问（history 应作为 state.recent_history 传给 Jev）；</li>
 *   <li>「原因」二字不等于 DIAG_TASK；同时涉及文档与实时状态时以最终问题为准；</li>
 *   <li>Jev 超时、Jev 抛异常、HTTP 非 2xx：一律归为 failed + UNKNOWN，不抛异常；</li>
 *   <li>模型返回非法 choice 字符串：一律归为 failed + UNKNOWN，绝不允许原始字符串进入结果；</li>
 *   <li>低置信度：intent 仍被解析，但 lowConfidence=true，供离线评估使用；</li>
 *   <li>候选类别难以区分（probabilities 接近）：不擅自切换执行链路，仅记录。</li>
 * </ul>
 *
 * <p>测试通过内存 Fake {@link JevClient} 打桩，<b>不调用任何真实付费接口</b>。</p>
 */
class IntentClassifierTest {

    private IntentProperties properties;
    private FakeJevClient fakeClient;
    private IntentClassifier classifier;

    @BeforeEach
    void setUp() {
        properties = new IntentProperties();
        properties.setEnabled(true);
        properties.setShadowMode(true);
        properties.setApiKey("test-only-not-a-real-key");
        properties.setModel("jev-latest");
        properties.setTimeoutMs(1500);
        properties.setLowConfidenceThreshold(0.5);
        properties.setHistoryTurns(2);
        properties.setHistorySnippetChars(200);
        properties.setQuestionSnippetChars(500);

        fakeClient = new FakeJevClient();
        classifier = new IntentClassifier(fakeClient, properties);
    }

    // ==================== 4 类典型问题 ====================

    @Test
    void docQaShouldBeClassifiedAsDocQa() {
        fakeClient.next("DOC_QA", 0.92, Map.of("DOC_QA", 0.92, "LIVE_QA", 0.03, "DIAG_TASK", 0.03, "CLARIFY", 0.02));

        IntentClassification r = classifier.classify("文档里 PAY_042 是什么意思？", List.of());

        assertEquals(IntentType.DOC_QA, r.getIntent());
        assertEquals("DOC_QA", r.getRawChoice());
        assertFalse(r.isFailed());
        assertFalse(r.isLowConfidence());
        assertTrue(r.getConfidence() > 0.9);
        assertNotNull(r.getProbabilities());
        assertEquals(4, r.getProbabilities().size());

        // 验证请求结构：Choice + 4 类固定 criteria + state.current_question
        JevRequest sent = fakeClient.lastRequest;
        assertNotNull(sent);
        assertEquals("jev-latest", sent.getModel());
        JevRequest.Question q = sent.getQuestions().get(IntentClassifier.QUESTION_ID);
        assertNotNull(q);
        assertEquals("choice", q.getType());
        assertEquals(4, q.getCriteria().size());
        assertTrue(q.getCriteria().containsKey("DOC_QA"));
        assertTrue(q.getCriteria().containsKey("LIVE_QA"));
        assertTrue(q.getCriteria().containsKey("DIAG_TASK"));
        assertTrue(q.getCriteria().containsKey("CLARIFY"));
        JevRequest.State state = (JevRequest.State) sent.getState();
        assertEquals("文档里 PAY_042 是什么意思？", state.getCurrentQuestion());
    }

    @Test
    void liveQaShouldBeClassifiedAsLiveQa() {
        fakeClient.next("LIVE_QA", 0.88, Map.of("LIVE_QA", 0.88, "DOC_QA", 0.05, "DIAG_TASK", 0.05, "CLARIFY", 0.02));

        IntentClassification r = classifier.classify("现在有哪些活动告警？", List.of());

        assertEquals(IntentType.LIVE_QA, r.getIntent());
        assertFalse(r.isFailed());
        assertFalse(r.isLowConfidence());
    }

    @Test
    void singleObjectAlertCauseQuestionShouldBeLiveQaNotDiagTask() {
        // 「原因」二字不等于 DIAG_TASK；单个明确对象的具体问题仍属 LIVE_QA
        fakeClient.next("LIVE_QA", 0.81, Map.of("LIVE_QA", 0.81, "DIAG_TASK", 0.12, "DOC_QA", 0.05, "CLARIFY", 0.02));

        IntentClassification r = classifier.classify("检查一下 payment-service 的 CPU 告警原因。", List.of());

        assertEquals(IntentType.LIVE_QA, r.getIntent(), "单个明确对象的告警原因问题应归为 LIVE_QA，而不是 DIAG_TASK");
        assertFalse(r.isFailed());
    }

    @Test
    void diagTaskShouldBeClassifiedAsDiagTask() {
        fakeClient.next("DIAG_TASK", 0.95, Map.of("DIAG_TASK", 0.95, "LIVE_QA", 0.03, "DOC_QA", 0.01, "CLARIFY", 0.01));

        IntentClassification r = classifier.classify("分析当前所有活动告警，逐条排查并生成报告。", List.of());

        assertEquals(IntentType.DIAG_TASK, r.getIntent());
        assertFalse(r.isFailed());
        assertFalse(r.isLowConfidence());
    }

    @Test
    void clarifyShouldBeClassifiedAsClarify() {
        fakeClient.next("CLARIFY", 0.72, Map.of("CLARIFY", 0.72, "LIVE_QA", 0.12, "DOC_QA", 0.10, "DIAG_TASK", 0.06));

        IntentClassification r = classifier.classify("帮我处理一下那个问题。", List.of());

        assertEquals(IntentType.CLARIFY, r.getIntent());
        assertFalse(r.isFailed());
        // CLARIFY 天然属于「不确定」，供离线评估使用
        assertTrue(r.isUncertain());
    }

    // ==================== 多轮上下文 / 追问 ====================

    @Test
    void followUpShouldCarryRecentHistoryIntoState() {
        fakeClient.next("LIVE_QA", 0.79, Map.of("LIVE_QA", 0.79, "DOC_QA", 0.10, "DIAG_TASK", 0.08, "CLARIFY", 0.03));

        List<Map<String, String>> history = new ArrayList<>();
        history.add(Map.of("role", "user", "content", "现在有哪些活动告警？"));
        history.add(Map.of("role", "assistant", "content", "当前有 3 条：payment-service HighCPU、order-service HighMemory、gateway 5xx。"));

        IntentClassification r = classifier.classify("第二条的触发时间是什么时候？", history);

        assertEquals(IntentType.LIVE_QA, r.getIntent());
        // 追问必须携带上一轮上下文
        JevRequest.State state = (JevRequest.State) fakeClient.lastRequest.getState();
        assertNotNull(state.getRecentHistory());
        assertEquals(2, state.getRecentHistory().size());
        assertEquals("user", state.getRecentHistory().get(0).getRole());
        assertEquals("assistant", state.getRecentHistory().get(1).getRole());
        assertTrue(state.getRecentHistory().get(1).getContent().contains("payment-service"));
    }

    @Test
    void historyShouldBeLimitedByConfiguredTurns() {
        fakeClient.next("LIVE_QA", 0.9, Map.of("LIVE_QA", 0.9));
        properties.setHistoryTurns(1); // 只保留最近 1 轮 = 2 条消息

        List<Map<String, String>> history = new ArrayList<>();
        history.add(Map.of("role", "user", "content", "很久之前的问题 A"));
        history.add(Map.of("role", "assistant", "content", "很久之前的回答 A"));
        history.add(Map.of("role", "user", "content", "刚才的问题 B"));
        history.add(Map.of("role", "assistant", "content", "刚才的回答 B"));

        classifier.classify("追问", history);

        JevRequest.State state = (JevRequest.State) fakeClient.lastRequest.getState();
        assertEquals(2, state.getRecentHistory().size());
        // 应该是最近的 2 条，最早的 A 被裁掉
        assertTrue(state.getRecentHistory().get(0).getContent().contains("B"));
    }

    @Test
    void longHistoryContentShouldBeTruncatedBeforeSending() {
        fakeClient.next("LIVE_QA", 0.9, Map.of("LIVE_QA", 0.9));
        properties.setHistorySnippetChars(10);

        String veryLong = "A".repeat(500);
        List<Map<String, String>> history = List.of(
                Map.of("role", "user", "content", veryLong),
                Map.of("role", "assistant", "content", "ok"));

        classifier.classify("追问", history);

        JevRequest.State state = (JevRequest.State) fakeClient.lastRequest.getState();
        assertEquals(10, state.getRecentHistory().get(0).getContent().length(),
                "历史内容必须按 historySnippetChars 截断，避免完整聊天内容外发");
    }

    // ==================== 低置信度 / 歧义 ====================

    @Test
    void lowConfidenceShouldStillResolveIntentButBeMarked() {
        // confidence 低于阈值：仍解析出 intent，但标记 lowConfidence，不擅自切换链路
        fakeClient.next("DOC_QA", 0.35, Map.of("DOC_QA", 0.35, "LIVE_QA", 0.32, "DIAG_TASK", 0.20, "CLARIFY", 0.13));

        IntentClassification r = classifier.classify("看看那个东西怎么写的", List.of());

        assertEquals(IntentType.DOC_QA, r.getIntent());
        assertTrue(r.isLowConfidence(), "confidence < 阈值应标记 lowConfidence");
        assertFalse(r.isFailed());
        assertTrue(r.isUncertain(), "低置信度应视为不确定，供离线评估");
    }

    @Test
    void ambiguousCandidatesShouldNotChangeBehaviour() {
        // 两类候选接近：影子模式只记录，不做任何链路切换
        fakeClient.next("LIVE_QA", 0.51, Map.of("LIVE_QA", 0.51, "DIAG_TASK", 0.49));

        IntentClassification r = classifier.classify("看看告警", List.of());

        assertEquals(IntentType.LIVE_QA, r.getIntent());
        assertFalse(r.isFailed());
        assertFalse(r.isLowConfidence(), "0.51 >= 阈值 0.5，非低置信度");
        // probabilities 完整保留，便于事后分析歧义
        assertEquals(2, r.getProbabilities().size());
    }

    // ==================== 异常兜底 ====================

    @Test
    void timeoutShouldBeHandledAsFailureWithoutThrowing() {
        fakeClient.throwOnNext = new JevClient.JevClientException("jev request timeout");

        IntentClassification r = classifier.classify("现在有哪些活动告警？", List.of());

        assertNotNull(r, "超时也必须返回结构化结果，不允许抛异常");
        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertTrue(r.isFailed());
        assertTrue(r.getFailureReason().contains("timeout"));
        assertEquals(0.0, r.getConfidence(), 1e-9);
    }

    @Test
    void httpErrorShouldBeHandledAsFailure() {
        fakeClient.throwOnNext = new JevClient.JevClientException("jev http status 429");

        IntentClassification r = classifier.classify("任意问题", List.of());

        assertTrue(r.isFailed());
        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertTrue(r.getFailureReason().contains("429"));
    }

    @Test
    void unexpectedRuntimeExceptionShouldNotPropagateToChat() {
        // 极端场景：Fake 客户端直接抛未受控 RuntimeException
        fakeClient.runtimeThrowOnNext = new RuntimeException("boom");

        IntentClassification r = classifier.classify("任意问题", List.of());

        assertTrue(r.isFailed());
        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertNotNull(r.getFailureReason());
        // 失败原因不应泄漏完整堆栈或密钥，只包含异常类名
        assertFalse(r.getFailureReason().contains("boom"),
                "failureReason 不应透传原始异常消息，避免带出敏感上下文");
    }

    @Test
    void illegalChoiceFromModelShouldBeMappedToUnknown() {
        // 模型返回了不在白名单内的字符串：必须映射为 UNKNOWN + failed，
        // 绝不允许原始字符串以任何形式进入 IntentType
        fakeClient.next("ROUTE_TO_RAG", 0.99, Map.of("ROUTE_TO_RAG", 0.99));

        IntentClassification r = classifier.classify("文档里 PAY_042 是什么意思？", List.of());

        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertTrue(r.isFailed());
        assertEquals("illegal choice from jev", r.getFailureReason());
        assertEquals("ROUTE_TO_RAG", r.getRawChoice(), "rawChoice 保留用于评估，但不能被业务代码直接使用");
    }

    @Test
    void nullChoiceShouldBeMappedToUnknown() {
        fakeClient.next(null, 0.5, Map.of());

        IntentClassification r = classifier.classify("任意问题", List.of());

        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertTrue(r.isFailed());
    }

    @Test
    void emptyAnswerMapShouldBeHandledAsFailure() {
        fakeClient.respondWith(new JevResponse()); // 无 answers

        IntentClassification r = classifier.classify("任意问题", List.of());

        assertTrue(r.isFailed());
        assertEquals(IntentType.UNKNOWN, r.getIntent());
    }

    // ==================== 开关 / 输入校验 ====================

    @Test
    void disabledClassifierShouldShortCircuitWithoutHttpCall() {
        properties.setEnabled(false);
        fakeClient.next("DOC_QA", 0.9, Map.of("DOC_QA", 0.9));

        IntentClassification r = classifier.classify("文档里 PAY_042 是什么意思？", List.of());

        assertTrue(r.isFailed());
        assertEquals(IntentType.UNKNOWN, r.getIntent());
        assertEquals("classifier disabled", r.getFailureReason());
        assertEquals(0, fakeClient.callCount.get(), "关闭开关时不能发起任何 HTTP 调用");
    }

    @Test
    void emptyQuestionShouldShortCircuit() {
        IntentClassification r1 = classifier.classify(null, List.of());
        IntentClassification r2 = classifier.classify("   ", List.of());

        assertTrue(r1.isFailed());
        assertTrue(r2.isFailed());
        assertEquals(0, fakeClient.callCount.get());
    }

    @Test
    void intentTypeFromChoiceShouldRejectArbitraryStrings() {
        // 白名单严格：只有 4 个合法值，其他一律 UNKNOWN
        assertEquals(IntentType.DOC_QA, IntentType.fromChoice("DOC_QA"));
        assertEquals(IntentType.LIVE_QA, IntentType.fromChoice("live_qa"));
        assertEquals(IntentType.DIAG_TASK, IntentType.fromChoice(" DIAG_TASK "));
        assertEquals(IntentType.CLARIFY, IntentType.fromChoice("CLARIFY"));
        assertEquals(IntentType.UNKNOWN, IntentType.fromChoice("ROUTE_TO_RAG"));
        assertEquals(IntentType.UNKNOWN, IntentType.fromChoice(""));
        assertEquals(IntentType.UNKNOWN, IntentType.fromChoice(null));
        assertEquals(IntentType.UNKNOWN, IntentType.fromChoice("UNKNOWN"),
                "UNKNOWN 只是内部兜底，模型即使返回 UNKNOWN 也视为非法");
    }

    // ==================== Fake JevClient ====================

    /** 内存 Fake：可编程下一次响应或异常，完全不触达真实接口 */
    private static class FakeJevClient implements JevClient {
        final AtomicInteger callCount = new AtomicInteger();
        JevRequest lastRequest;
        private JevResponse nextResponse;
        JevClientException throwOnNext;
        RuntimeException runtimeThrowOnNext;

        void next(String choice, double confidence, Map<String, Double> probs) {
            JevResponse resp = new JevResponse();
            resp.setModel("jev-1.13.0");
            JevResponse.Answer ans = new JevResponse.Answer();
            ans.setType("choice");
            ans.setChoice(choice);
            ans.setConfidence(confidence);
            ans.setProbabilities(probs == null ? Map.of() : new LinkedHashMap<>(probs));
            Map<String, JevResponse.Answer> answers = new LinkedHashMap<>();
            answers.put(IntentClassifier.QUESTION_ID, ans);
            resp.setAnswers(answers);
            this.nextResponse = resp;
        }

        void respondWith(JevResponse resp) {
            this.nextResponse = resp;
        }

        @Override
        public JevResponse systemOne(JevRequest request) throws JevClientException {
            callCount.incrementAndGet();
            this.lastRequest = request;
            if (runtimeThrowOnNext != null) {
                RuntimeException e = runtimeThrowOnNext;
                runtimeThrowOnNext = null;
                throw e;
            }
            if (throwOnNext != null) {
                JevClientException e = throwOnNext;
                throwOnNext = null;
                throw e;
            }
            return nextResponse;
        }
    }
}
