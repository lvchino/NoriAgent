package org.example.router;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.agent.tool.QueryMetricsTools;
import org.example.config.IntentProperties;
import org.example.intent.DiagnosisScope;
import org.example.intent.DiagnosisScopeExtractor;
import org.example.intent.IntentClassification;
import org.example.intent.IntentClassifier;
import org.example.intent.IntentType;
import org.example.dto.OpsExperience;
import org.example.service.AiOpsService;
import org.example.service.ChatService;
import org.example.service.DiagnosisOutcome;
import org.example.service.RagService;
import org.example.service.VectorSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 统一聊天入口路由器。
 *
 * <p>根据 Jev 意图分类把请求分流到三条链路，并统一会话历史、SSE 输出与错误处理：</p>
 * <ul>
 *   <li>{@link IntentType#DOC_QA} → {@link RagService}（向量+关键词混合检索问答）</li>
 *   <li>{@link IntentType#LIVE_QA} → 现有 ReAct 链路（{@link ChatService}）</li>
 *   <li>{@link IntentType#DIAG_TASK} → 计划驱动告警诊断（{@link AiOpsService#executeDiagnosisTask}）</li>
 *   <li>{@link IntentType#CLARIFY} → 固定澄清话术（默认不调用 LLM）</li>
 * </ul>
 *
 * <p>降级策略（均可配置，见 {@link IntentProperties}）：</p>
 * <ul>
 *   <li>Jev 失败 / 超时 / 返回 UNKNOWN → 回退到 {@code fallbackIntent}（默认 LIVE_QA）</li>
 *   <li>低置信度且 {@code fallbackOnLowConfidence=true} → 回退到 {@code fallbackIntent}</li>
 *   <li>CLARIFY 且 {@code clarifyDirectReply=true} → 直接返回澄清话术</li>
 *   <li>DIAG_TASK 但范围无法抽取 → 转为 CLARIFY 处理，不猜测范围</li>
 * </ul>
 *
 * <p>路由开关 {@code routingEnabled=false} 时，本类不改变行为，由控制器继续走原有 ReAct 链路。</p>
 */
@Service
public class ChatRouter {

    private static final Logger logger = LoggerFactory.getLogger(ChatRouter.class);

    private final IntentClassifier classifier;
    private final IntentProperties properties;
    private final RagService ragService;
    private final ChatService chatService;
    private final AiOpsService aiOpsService;
    private final DiagnosisScopeExtractor scopeExtractor;
    private final QueryMetricsTools queryMetricsTools;

    /** 序列化经验草稿为 JSON，经 SSE experience 事件推给前端 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 路由分类专用单线程执行器，用于对 classify 施加 routingTimeoutMs 硬超时 */
    private final ExecutorService routingExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "intent-routing");
        t.setDaemon(true);
        return t;
    });

    /**
     * 诊断执行线程池：把长耗时的多 Agent 诊断放到独立线程，
     * 使路由线程能在等待期间定期发送 SSE 心跳并对诊断施加总时限。
     */
    private final ExecutorService diagnosisExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "diag-worker");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public ChatRouter(IntentClassifier classifier,
                      IntentProperties properties,
                      RagService ragService,
                      ChatService chatService,
                      AiOpsService aiOpsService,
                      DiagnosisScopeExtractor scopeExtractor,
                      QueryMetricsTools queryMetricsTools) {
        this.classifier = classifier;
        this.properties = properties;
        this.ragService = ragService;
        this.chatService = chatService;
        this.aiOpsService = aiOpsService;
        this.scopeExtractor = scopeExtractor;
        this.queryMetricsTools = queryMetricsTools;
    }

    /** 路由是否启用（enabled + routingEnabled 同时为 true） */
    public boolean isRoutingActive() {
        return properties.isEnabled() && properties.isRoutingEnabled();
    }

    /**
     * 执行路由：分类 → 降级决策 → 分发到对应链路 → 通过 sink 输出。
     *
     * @return 路由结果元数据（含完整答案，供会话历史保存）
     */
    public RoutingResult route(String sessionId, String question, List<Map<String, String>> history, ChatStreamSink sink) {
        IntentClassification classification = classifyForRouting(question, history);
        ResolvedIntent resolved = resolveIntent(classification);

        logger.info("[router] session={} routedIntent={} chain={} degraded={} reason={}",
                safe(sessionId), resolved.intent, resolved.chain, resolved.degraded, safe(resolved.reason));

        try {
            switch (resolved.intent) {
                case DOC_QA:
                    return runDocQa(question, history, sink, classification, resolved);
                case DIAG_TASK:
                    return runDiagTask(question, history, sink, classification, resolved);
                case CLARIFY:
                    return runClarify(sink, classification, resolved);
                case LIVE_QA:
                default:
                    return runLiveQa(question, history, sink, classification, resolved);
            }
        } catch (RuntimeException e) {
            // 任何链路抛出的未受控异常都在此兜底，保证 SSE 不会悬挂
            logger.error("[router] chain execution failed: {}", e.getClass().getSimpleName(), e);
            sink.sendError("处理请求时发生内部错误，请稍后重试。");
            sink.sendDone();
            return RoutingResult.builder()
                    .chain(resolved.chain)
                    .routedIntent(resolved.intent)
                    .classification(classification)
                    .degraded(resolved.degraded)
                    .reason("chain error: " + e.getClass().getSimpleName())
                    .fullAnswer("")
                    .success(false)
                    .build();
        }
    }

    // ==================== 分类与降级决策 ====================

    /**
     * 路由模式下的分类：对 classify 施加 routingTimeoutMs 硬超时。
     * 超时/异常一律返回 failed 分类，由 resolveIntent 降级。
     */
    IntentClassification classifyForRouting(String question, List<Map<String, String>> history) {
        long timeoutMs = Math.max(500, properties.getRoutingTimeoutMs());
        Future<IntentClassification> future = null;
        try {
            future = routingExecutor.submit(() -> classifier.classify(question, history));
            IntentClassification result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return result != null ? result : failedClassification("null classification");
        } catch (TimeoutException e) {
            if (future != null) {
                future.cancel(true);
            }
            logger.warn("[router] classification timeout after {}ms", timeoutMs);
            return failedClassification("routing classification timeout");
        } catch (Exception e) {
            logger.warn("[router] classification failed: {}", e.getClass().getSimpleName());
            return failedClassification("routing classification error: " + e.getClass().getSimpleName());
        }
    }

    private IntentClassification failedClassification(String reason) {
        return IntentClassification.builder()
                .intent(IntentType.UNKNOWN)
                .failed(true)
                .failureReason(reason)
                .build();
    }

    /**
     * 把分类结果解析为最终路由意图，应用降级策略。
     */
    ResolvedIntent resolveIntent(IntentClassification c) {
        IntentType fallback = parseFallbackIntent();

        // 1) 分类失败 / UNKNOWN → 降级
        if (c == null || c.isFailed() || c.getIntent() == IntentType.UNKNOWN) {
            String reason = c == null ? "no classification" : c.getFailureReason();
            return ResolvedIntent.degraded(fallback, RoutingResult.Chain.FALLBACK,
                    "jev failed/unknown: " + safe(reason));
        }

        // 2) 低置信度 → 按配置降级
        if (c.isLowConfidence() && properties.isFallbackOnLowConfidence()) {
            return ResolvedIntent.degraded(fallback, RoutingResult.Chain.FALLBACK,
                    "low confidence " + String.format("%.3f", c.getConfidence()));
        }

        // 3) CLARIFY → 直接澄清或降级
        if (c.getIntent() == IntentType.CLARIFY) {
            if (properties.isClarifyDirectReply()) {
                return ResolvedIntent.direct(IntentType.CLARIFY, RoutingResult.Chain.CLARIFY, "clarify");
            }
            return ResolvedIntent.degraded(fallback, RoutingResult.Chain.FALLBACK, "clarify->fallback");
        }

        // 4) 正常路由
        RoutingResult.Chain chain = switch (c.getIntent()) {
            case DOC_QA -> RoutingResult.Chain.DOC_QA;
            case DIAG_TASK -> RoutingResult.Chain.DIAG_TASK;
            case LIVE_QA -> RoutingResult.Chain.LIVE_QA;
            default -> RoutingResult.Chain.FALLBACK;
        };
        return ResolvedIntent.direct(c.getIntent(), chain, null);
    }

    private IntentType parseFallbackIntent() {
        IntentType t = IntentType.fromChoice(properties.getFallbackIntent());
        // fallback 配置非法时，保守回退到 LIVE_QA（原有 ReAct）
        return (t == IntentType.UNKNOWN || t == IntentType.CLARIFY) ? IntentType.LIVE_QA : t;
    }

    // ==================== 三条链路 ====================

    /** DOC_QA → RagService（混合检索问答） */
    private RoutingResult runDocQa(String question, List<Map<String, String>> history,
                                   ChatStreamSink sink, IntentClassification c, ResolvedIntent resolved) {
        StringBuilder full = new StringBuilder();
        AtomicReference<String> errorRef = new AtomicReference<>();

        ragService.queryStream(question, history, new RagService.StreamCallback() {
            @Override
            public void onSearchResults(List<VectorSearchService.SearchResult> results) {
                logger.info("[router-docqa] retrieved {} doc chunk(s)", results == null ? 0 : results.size());
            }

            @Override
            public void onReasoningChunk(String chunk) {
                // thinking 模型的推理过程不直接展示，避免干扰前端
            }

            @Override
            public void onContentChunk(String chunk) {
                if (chunk != null && !chunk.isEmpty()) {
                    full.append(chunk);
                    sink.sendContent(chunk);
                }
            }

            @Override
            public void onComplete(String fullContent, String fullReasoning) {
                // 检索为空等场景下，RagService 只通过 onComplete 返回提示语，不会走 onContentChunk；
                // 此时需把提示语补发给前端并计入答案，避免空回答（正常流式路径 full 已有内容，不重复发送）。
                if (full.length() == 0 && fullContent != null && !fullContent.isEmpty()) {
                    full.append(fullContent);
                    sink.sendContent(fullContent);
                }
            }

            @Override
            public void onError(Exception e) {
                logger.warn("[router-docqa] rag stream error: {}", e.getClass().getSimpleName());
                errorRef.set(e.getClass().getSimpleName());
            }
        });

        String answer = full.toString();
        if (errorRef.get() != null && answer.isEmpty()) {
            sink.sendError("文档问答链路执行失败，请稍后重试或改用实时问答。");
            sink.sendDone();
            return resultBuilder(resolved, c).fullAnswer("").success(false)
                    .reason("rag error: " + errorRef.get()).build();
        }
        sink.sendDone();
        return resultBuilder(resolved, c).fullAnswer(answer).success(true).build();
    }

    /** LIVE_QA → 现有 ReAct 链路 */
    private RoutingResult runLiveQa(String question, List<Map<String, String>> history,
                                    ChatStreamSink sink, IntentClassification c, ResolvedIntent resolved) {
        DashScopeApi dashScopeApi = chatService.createDashScopeApi();
        DashScopeChatModel chatModel = chatService.createStandardChatModel(dashScopeApi);
        String systemPrompt = chatService.buildSystemPrompt(history);
        ReactAgent agent = chatService.createReactAgent(chatModel, systemPrompt);

        StringBuilder full = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> errorRef = new AtomicReference<>();

        Flux<NodeOutput> stream;
        try {
            stream = agent.stream(question);
        } catch (GraphRunnerException e) {
            logger.warn("[router-liveqa] react agent start failed: {}", e.getClass().getSimpleName());
            sink.sendError("实时问答链路启动失败：" + e.getClass().getSimpleName());
            sink.sendDone();
            return resultBuilder(resolved, c).fullAnswer("").success(false)
                    .reason("react start error: " + e.getClass().getSimpleName()).build();
        }
        stream.subscribe(
                output -> {
                    if (output instanceof StreamingOutput so) {
                        OutputType type = so.getOutputType();
                        if (type == OutputType.AGENT_MODEL_STREAMING) {
                            String chunk = so.message().getText();
                            if (chunk != null && !chunk.isEmpty()) {
                                full.append(chunk);
                                sink.sendContent(chunk);
                            }
                        }
                    }
                },
                error -> {
                    logger.warn("[router-liveqa] react stream error: {}", error.getClass().getSimpleName());
                    errorRef.set(error.getClass().getSimpleName());
                    latch.countDown();
                },
                latch::countDown
        );

        try {
            // ReAct 可能涉及多轮工具调用，给足超时；超时后如实报错，不悬挂 SSE
            if (!latch.await(300, TimeUnit.SECONDS)) {
                errorRef.set("react stream timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            errorRef.set("interrupted");
        }

        String answer = full.toString();
        if (errorRef.get() != null && answer.isEmpty()) {
            sink.sendError("实时问答链路执行失败：" + errorRef.get());
            sink.sendDone();
            return resultBuilder(resolved, c).fullAnswer("").success(false)
                    .reason("react error: " + errorRef.get()).build();
        }
        sink.sendDone();
        return resultBuilder(resolved, c).fullAnswer(answer).success(true).build();
    }

    /** DIAG_TASK → 计划驱动告警诊断 */
    private RoutingResult runDiagTask(String question, List<Map<String, String>> history,
                                      ChatStreamSink sink, IntentClassification c, ResolvedIntent resolved) {
        // 1) 抽取并校验诊断范围（Jev 只做意图分类，范围另行抽取）
        //    一次性获取活动告警原始 JSON：既用于解析已知服务名做范围校验，
        //    也作为诊断上下文的缓存种子透传给下游，避免路由与 Planner 重复查询 Prometheus。
        AlertsSnapshot snapshot = currentAlertsSnapshot();
        DiagnosisScope scope = scopeExtractor.extract(question, snapshot.knownServices);
        if (scope == null) {
            // 范围无法可靠判断 → 转 CLARIFY，不猜测、不默认全量
            logger.info("[router-diag] cannot extract scope, fallback to clarify");
            String msg = properties.getClarifyMessage();
            sink.sendContent(msg);
            sink.sendDone();
            return RoutingResult.builder()
                    .chain(RoutingResult.Chain.CLARIFY)
                    .routedIntent(IntentType.CLARIFY)
                    .classification(c)
                    .degraded(true)
                    .reason("diag scope unclear")
                    .fullAnswer(msg)
                    .success(true)
                    .build();
        }
        logger.info("[router-diag] extracted scope: {}", scope);

        // 2) 执行诊断：放到独立线程，主线程在等待期间定期发心跳，并施加总时限兜底。
        //    结构化进度事件（预检/编排/提取报告 + 各工具调用）由诊断线程经 sink::sendProgressEvent 实时推送；
        //    心跳与进度都不进入最终回答正文，前端单独展示。
        sink.sendProgress("正在按范围执行告警诊断：" + describeScope(scope));

        long heartbeatMs = Math.max(3, properties.getDiagHeartbeatSeconds()) * 1000L;
        long timeoutMs = Math.max(30, properties.getDiagTimeoutSeconds()) * 1000L;
        final long diagStartMs = System.currentTimeMillis();
        final String seedAlertsJson = snapshot.rawJson;

        Future<DiagnosisOutcome> future = diagnosisExecutor.submit(() -> {
            DashScopeApi dashScopeApi = chatService.createDashScopeApi();
            DashScopeChatModel chatModel = chatService.createChatModel(dashScopeApi, 0.3, 8000, 0.9);
            ToolCallback[] toolCallbacks = chatService.getToolCallbacks();
            // 透传路由阶段已查到的告警作为缓存种子：Planner 首次 queryPrometheusAlerts 直接命中
            return aiOpsService.executeDiagnosisTask(chatModel, toolCallbacks, scope,
                    sink::sendProgressEvent, seedAlertsJson);
        });

        DiagnosisOutcome outcome;
        try {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                try {
                    outcome = future.get(heartbeatMs, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException tick) {
                    // 一个心跳周期内仍未完成：先看是否超过总时限，否则发一次心跳继续等
                    if (System.currentTimeMillis() >= deadline) {
                        future.cancel(true);
                        logger.warn("[router-diag] 诊断超过总时限 {}s，已中止", timeoutMs / 1000);
                        sink.sendError("告警诊断超时（超过 " + (timeoutMs / 1000) + " 秒）已中止，请缩小排查范围或稍后重试。");
                        sink.sendDone();
                        return resultBuilder(resolved, c).fullAnswer("").success(false)
                                .reason("diagnosis timeout").build();
                    }
                    // 心跳既维持连接活性，也能在客户端已断开时立即感知（sink 会标记不可用并跳过后续发送）；
                    // 携带已执行秒数，前端据此展示「已执行 Xs」计时器，消除长时间静默的「卡死感」
                    sink.sendHeartbeat((System.currentTimeMillis() - diagStartMs) / 1000);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            logger.warn("[router-diag] 诊断等待被中断");
            sink.sendError("告警诊断被中断，请重试。");
            sink.sendDone();
            return resultBuilder(resolved, c).fullAnswer("").success(false)
                    .reason("diagnosis interrupted").build();
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            logger.error("[router-diag] diagnosis execution failed: {}", cause.getClass().getSimpleName(), cause);
            sink.sendError("告警诊断执行异常：" + cause.getClass().getSimpleName());
            sink.sendDone();
            return resultBuilder(resolved, c).fullAnswer("").success(false)
                    .reason("diagnosis error: " + cause.getClass().getSimpleName()).build();
        }

        // 3) 诊断完成：输出报告或失败原因
        if (outcome.isSuccess() || outcome.isNoMatchingAlerts()) {
            String report = outcome.getReportText();
            emitInChunks(report, sink);
            // 在 done（会关闭连接）之前推送经验草稿，供前端弹窗确认沉淀
            emitExperienceDrafts(outcome, sink);
            sink.sendDone();
            return resultBuilder(resolved, c)
                    .chain(RoutingResult.Chain.DIAG_TASK)
                    .fullAnswer(report)
                    .success(true)
                    .reason(outcome.isNoMatchingAlerts() ? "no matching alerts" : null)
                    .build();
        }
        // FAILED
        String failMsg = "告警诊断未能完成：" + safe(outcome.getFailureReason());
        sink.sendContent(failMsg);
        sink.sendDone();
        return resultBuilder(resolved, c).fullAnswer(failMsg).success(false)
                .reason("diagnosis failed").build();
    }

    /** CLARIFY → 固定澄清话术 */
    private RoutingResult runClarify(ChatStreamSink sink, IntentClassification c, ResolvedIntent resolved) {
        String msg = properties.getClarifyMessage();
        sink.sendContent(msg);
        sink.sendDone();
        return resultBuilder(resolved, c).fullAnswer(msg).success(true).build();
    }

    // ==================== 辅助 ====================

    /** 查询当前活动告警，一次性返回原始 JSON 与从中抽取的已知服务名集合 */
    private AlertsSnapshot currentAlertsSnapshot() {
        try {
            String rawJson = queryMetricsTools.queryPrometheusAlerts();
            Set<String> knownServices = scopeExtractor.extractKnownServicesFromAlerts(List.of(rawJson));
            return new AlertsSnapshot(rawJson, knownServices);
        } catch (RuntimeException e) {
            logger.warn("[router-diag] failed to build known services: {}", e.getClass().getSimpleName());
            return new AlertsSnapshot(null, Set.of());
        }
    }

    /** 路由阶段的活动告警快照：原始 JSON（作诊断缓存种子）+ 已知服务名集合（作范围校验） */
    private static final class AlertsSnapshot {
        final String rawJson;
        final Set<String> knownServices;

        AlertsSnapshot(String rawJson, Set<String> knownServices) {
            this.rawJson = rawJson;
            this.knownServices = knownServices;
        }
    }

    private void emitInChunks(String text, ChatStreamSink sink) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int chunkSize = 50;
        for (int i = 0; i < text.length(); i += chunkSize) {
            int end = Math.min(i + chunkSize, text.length());
            sink.sendContent(text.substring(i, end));
        }
    }

    /**
     * 把诊断抽取出的经验草稿序列化为 JSON 并通过 sink 推送。
     * 序列化异常仅记 warn，不影响报告输出与 done（沉淀为可选增强，不能阻断主流程）。
     */
    private void emitExperienceDrafts(DiagnosisOutcome outcome, ChatStreamSink sink) {
        List<OpsExperience> drafts = outcome.getExperienceDrafts();
        if (drafts == null || drafts.isEmpty()) {
            return;
        }
        try {
            sink.sendExperience(objectMapper.writeValueAsString(drafts));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            logger.warn("[router-diag] 经验草稿序列化失败，跳过弹窗: {}", e.getClass().getSimpleName());
        }
    }

    private String describeScope(DiagnosisScope scope) {
        return scope.isSpecificService()
                ? "指定服务「" + scope.getServiceName() + "」的当前活动告警"
                : "全部当前活动告警";
    }

    private RoutingResult.Builder resultBuilder(ResolvedIntent resolved, IntentClassification c) {
        return RoutingResult.builder()
                .chain(resolved.chain)
                .routedIntent(resolved.intent)
                .classification(c)
                .degraded(resolved.degraded)
                .reason(resolved.reason);
    }

    private static String safe(String s) {
        return s == null ? "-" : s;
    }

    /** 降级决策结果 */
    static final class ResolvedIntent {
        final IntentType intent;
        final RoutingResult.Chain chain;
        final boolean degraded;
        final String reason;

        private ResolvedIntent(IntentType intent, RoutingResult.Chain chain, boolean degraded, String reason) {
            this.intent = intent;
            this.chain = chain;
            this.degraded = degraded;
            this.reason = reason;
        }

        static ResolvedIntent direct(IntentType intent, RoutingResult.Chain chain, String reason) {
            return new ResolvedIntent(intent, chain, false, reason);
        }

        static ResolvedIntent degraded(IntentType intent, RoutingResult.Chain chain, String reason) {
            return new ResolvedIntent(intent, chain, true, reason);
        }
    }
}
