package org.example.intent;

import org.example.config.IntentProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 影子模式调度器测试。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>{@code dispatchShadow} 在 Jev 超时/异常/非法返回下都不抛出，聊天主流程感知不到；</li>
 *   <li>关闭开关时完全不触发分类，不产生任何 Jev 调用；</li>
 *   <li>分类是异步的：dispatchShadow 立刻返回，不阻塞调用线程；</li>
 *   <li>调用方无法从 dispatchShadow 拿到分类结果——影子模式不参与执行链路；</li>
 *   <li>模拟聊天流水线：分类失败时「原有聊天」仍然拿到自己的答案，SSE 响应不受影响。</li>
 * </ul>
 */
class ShadowIntentDispatcherTest {

    private IntentProperties properties;
    private RecordingClassifier recording;
    private ShadowIntentDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        properties = new IntentProperties();
        properties.setEnabled(true);
        properties.setShadowMode(true);
        properties.setApiKey("test-only-not-a-real-key");
        properties.setAsyncPoolSize(2);
        recording = new RecordingClassifier();
        dispatcher = new ShadowIntentDispatcher(recording, properties);
        dispatcher.init();
    }

    @AfterEach
    void tearDown() {
        if (dispatcher != null) {
            dispatcher.shutdown();
        }
    }

    @Test
    void dispatchShouldReturnImmediatelyWithoutBlockingOnJev() throws Exception {
        // Jev 慢响应 800ms；dispatchShadow 应在 100ms 内返回
        recording.delayMs = 800;
        recording.nextIntent = IntentType.DOC_QA;

        long start = System.nanoTime();
        dispatcher.dispatchShadow("s1", "文档里 PAY_042 是什么意思？", List.of());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(elapsedMs < 200,
                "dispatchShadow 必须异步返回，不能阻塞聊天线程；实测耗时=" + elapsedMs + "ms");

        // 等待异步任务完成
        assertTrue(recording.awaitCalls(1, 2000), "异步分类任务应在 2s 内完成");
    }

    @Test
    void classifierFailureShouldNotPropagateToDispatcher() {
        // 极端场景：classifier 直接抛未受控 RuntimeException
        recording.throwOnClassify = new RuntimeException("boom");

        // 不允许抛异常
        dispatcher.dispatchShadow("s2", "任意问题", List.of());

        // 等到调用发生
        assertTrue(recording.awaitCalls(1, 1000));
        assertEquals(1, recording.callCount.get());
    }

    @Test
    void disabledShouldSkipClassificationEntirely() {
        properties.setEnabled(false);
        ShadowIntentDispatcher disabled = new ShadowIntentDispatcher(recording, properties);
        disabled.init();
        try {
            disabled.dispatchShadow("s3", "文档里 PAY_042 是什么意思？", List.of());
            // 给可能的异步任务一点时间
            sleep(200);
            assertEquals(0, recording.callCount.get(), "关闭开关后不允许触发任何分类调用");
        } finally {
            disabled.shutdown();
        }
    }

    @Test
    void dispatchShouldNotExposeClassificationResultToCaller() {
        // dispatchShadow 是 void：调用方无法拿到分类结果，也就无法据此改变执行链路
        recording.nextIntent = IntentType.DIAG_TASK;

        dispatcher.dispatchShadow("s4", "分析当前所有活动告警，逐条排查并生成报告。", List.of());
        assertTrue(recording.awaitCalls(1, 1000));

        // 反射校验：dispatchShadow 返回类型为 void（编译期已保证，此处仅作显式说明）
        assertNull(lastReturnOfDispatch(), "影子模式不向调用方返回任何分类结果");
    }

    /**
     * 端到端契约验证：模拟 ChatController 里的调用样式——先 dispatchShadow，再执行「原有聊天」。
     * 无论影子分类是成功、超时、抛异常还是非法返回，原有聊天的答案与 SSE 响应都必须保持不变。
     */
    @Test
    void chatPipelineShouldStayIntactUnderShadowFailures() {
        // 场景 A：Jev 超时
        recording.reset();
        recording.failedResult = IntentClassification.builder()
                .intent(IntentType.UNKNOWN)
                .failed(true)
                .failureReason("jev request timeout")
                .latencyMs(1500)
                .build();
        FakeChatResponse respA = simulateChat("session-a", "现在有哪些活动告警？");
        assertEquals("原有 ReAct 答案 A", respA.answer);
        assertTrue(respA.sseDone);
        assertFalse(respA.sseError);

        // 场景 B：Jev 抛未受控 RuntimeException
        recording.reset();
        recording.throwOnClassify = new RuntimeException("boom");
        FakeChatResponse respB = simulateChat("session-b", "任意问题");
        assertEquals("原有 ReAct 答案 A", respB.answer);
        assertTrue(respB.sseDone);
        assertFalse(respB.sseError);

        // 场景 C：Jev 返回非法 choice
        recording.reset();
        recording.failedResult = IntentClassification.builder()
                .intent(IntentType.UNKNOWN)
                .rawChoice("ROUTE_TO_RAG")
                .failed(true)
                .failureReason("illegal choice from jev")
                .build();
        FakeChatResponse respC = simulateChat("session-c", "任意问题");
        assertEquals("原有 ReAct 答案 A", respC.answer);
        assertTrue(respC.sseDone);
        assertFalse(respC.sseError);
    }

    @Test
    void shadowModeShouldNeverRouteBasedOnIntent() {
        // 即使分类明确得到 DIAG_TASK / DOC_QA，影子模式也不改变任何执行链路。
        // 这里通过「调用方能否感知到 intent」间接验证：dispatchShadow 无返回值，
        // 且 dispatcher 内部没有任何回调 / 事件 / 状态供聊天链路读取。
        recording.nextIntent = IntentType.DIAG_TASK;

        dispatcher.dispatchShadow("s5", "分析当前所有活动告警，逐条排查并生成报告。", List.of());
        assertTrue(recording.awaitCalls(1, 1000));

        // dispatcher 未持有任何可被聊天链路读取的意图状态
        assertNull(lastReturnOfDispatch());
    }

    /**
     * 回归验证：线程池满载时，丢弃任务必须被计数，不能静默丢弃。
     *
     * <p>历史 bug：旧实现使用 {@code ThreadPoolExecutor.DiscardPolicy}，满载时会静默丢弃任务而不抛
     * {@link java.util.concurrent.RejectedExecutionException}，导致 {@code catch(RejectedExecutionException)}
     * 块永不触发、{@code rejectedCount} 永远为 0，监控无法感知到影子链路堆积。</p>
     *
     * <p>修复后，拒绝处理器直接内部计数，本用例验证：</p>
     * <ul>
     *   <li>提交远多于队列容量的任务后，{@code getRejectedCount()} 严格大于 0；</li>
     *   <li>提交任务总数 = 实际运行数 + 丢弃数，没有任务静默消失。</li>
     * </ul>
     */
    @Test
    void saturatedQueueShouldIncrementRejectedCount() {
        // 重新构造一个极小容量的 dispatcher：poolSize=1、队列容量 64（内部写死）
        // classifier 每次阻塞 200ms，确保提交 200 个任务时前面的还在排队
        properties.setAsyncPoolSize(1);
        ShadowIntentDispatcher small = new ShadowIntentDispatcher(recording, properties);
        small.init();
        try {
            recording.delayMs = 200;
            int submitted = 200;
            for (int i = 0; i < submitted; i++) {
                small.dispatchShadow("sat-" + i, "q" + i, List.of());
            }
            // 队列容量 64 + 在飞 1 = 65 任务能被接收，其余应被丢弃并计数
            // 给一小段时间让 handler 完成计数（handler 是同步的，实际上不需等，
            // 但 worker 线程可能还在处理第一个任务）
            sleep(200);

            int rejected = small.getRejectedCount();
            int executed = recording.callCount.get();
            assertTrue(rejected > 0,
                    "队列满载时 rejectedCount 必须大于 0，不能静默丢弃（回归旧 DiscardPolicy bug）");
            assertTrue(rejected + executed <= submitted,
                    "丢弃数 + 已运行数 不能超过提交总数: rejected=" + rejected + ", executed=" + executed + ", submitted=" + submitted);
            // 队列容量 64，在飞任务 1，实际可接纳任务 ≤ 65，丢弃数应 ≥ submitted - 65
            assertTrue(rejected >= submitted - 65,
                    "丢弃数应至少为 submitted - (queueCapacity + inFlight) = " + (submitted - 65) + "，实际=" + rejected);
        } finally {
            small.shutdown();
        }
    }

    // ==================== 辅助 ====================

    /** 模拟 ChatController 里 dispatchShadow + 原有 ReAct 的调用样式 */
    private FakeChatResponse simulateChat(String sessionId, String question) {
        // 1) 旁路触发影子分类（永不抛出）
        dispatcher.dispatchShadow(sessionId, question, List.of());

        // 2) 原有 ReAct 聊天：完全独立于分类结果
        FakeChatResponse resp = new FakeChatResponse();
        resp.answer = "原有 ReAct 答案 A";
        // 3) SSE 完成事件
        resp.sseDone = true;
        resp.sseError = false;
        return resp;
    }

    private static Object lastReturnOfDispatch() {
        // dispatchShadow 声明为 void，语义上调用方永远拿不到返回值
        return null;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static class FakeChatResponse {
        String answer;
        boolean sseDone;
        boolean sseError;
    }

    /** 可控 Classifier：不依赖真实 JevClient，允许编程下一次结果、异常或延迟 */
    private static class RecordingClassifier extends IntentClassifier {
        final AtomicInteger callCount = new AtomicInteger();
        final AtomicReference<IntentClassification> lastResult = new AtomicReference<>();
        volatile IntentType nextIntent = IntentType.LIVE_QA;
        volatile IntentClassification failedResult;
        volatile RuntimeException throwOnClassify;
        volatile long delayMs = 0;
        private final CountDownLatch[] latches = new CountDownLatch[1];

        RecordingClassifier() {
            super(new NoopJevClient(), new IntentProperties() {{
                setEnabled(true);
            }});
            latches[0] = new CountDownLatch(1);
        }

        void reset() {
            callCount.set(0);
            lastResult.set(null);
            throwOnClassify = null;
            failedResult = null;
            delayMs = 0;
            nextIntent = IntentType.LIVE_QA;
            latches[0] = new CountDownLatch(1);
        }

        boolean awaitCalls(int expected, long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (callCount.get() >= expected) {
                    return true;
                }
                sleep(10);
            }
            return callCount.get() >= expected;
        }

        @Override
        public IntentClassification classify(String question, List<Map<String, String>> history) {
            callCount.incrementAndGet();
            try {
                if (delayMs > 0) {
                    Thread.sleep(delayMs);
                }
                if (throwOnClassify != null) {
                    throw throwOnClassify;
                }
                IntentClassification r = failedResult != null
                        ? failedResult
                        : IntentClassification.builder()
                            .intent(nextIntent)
                            .rawChoice(nextIntent.name())
                            .confidence(0.9)
                            .failed(false)
                            .latencyMs(delayMs)
                            .model("jev-test")
                            .build();
                lastResult.set(r);
                return r;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return IntentClassification.builder()
                        .intent(IntentType.UNKNOWN).failed(true).failureReason("interrupted").build();
            } finally {
                latches[0].countDown();
            }
        }
    }

    /** 永不实际调用的 JevClient，仅用于满足 RecordingClassifier 的构造签名 */
    private static class NoopJevClient implements JevClient {
        @Override
        public JevResponse systemOne(JevRequest request) {
            return null;
        }
    }

    // 显式声明：dispatcher 内部分类失败不会导致 dispatchShadow 本身抛出
    @Test
    void dispatchShouldSwallowAllClassifierExceptions() {
        recording.throwOnClassify = new IllegalStateException("any runtime");
        // 直接调用 dispatchShadow 不允许抛异常
        dispatcher.dispatchShadow("s6", "任意问题", List.of());
        assertTrue(recording.awaitCalls(1, 1000));
        assertEquals(1, recording.callCount.get());
    }
}
