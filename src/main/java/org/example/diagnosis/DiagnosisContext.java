package org.example.diagnosis;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 单次诊断任务的请求级上下文（ThreadLocal 绑定）。
 *
 * <p>承载三件事：</p>
 * <ol>
 *   <li><b>工具结果幂等缓存</b>：同一次诊断内，对相同参数的告警/日志/向量检索直接复用结果，
 *       消除「路由阶段与 Planner 重复查告警」以及「Replan 第二轮全量重查」的重复 I/O；</li>
 *   <li><b>结构化进度回调</b>：工具执行时经此推送 {@link ProgressEvent}，供 SSE 实时反馈；</li>
 *   <li><b>计时基准</b>：记录诊断起始时间，用于计算事件 elapsedMs。</li>
 * </ol>
 *
 * <p>约束：诊断多 Agent 编排在同一 {@code diag-worker} 线程内同步执行（未配置并行 executor），
 * 故 ThreadLocal 足以覆盖全部工具调用。若未来引入并行节点，需在子线程显式传播本上下文。
 * 未 {@link #begin} 时 {@link #current()} 返回 {@code null}，工具据此跳过缓存与进度，
 * 保证 DOC_QA/RAG 等非诊断链路完全不受影响。</p>
 */
public final class DiagnosisContext {

    /** 活动告警查询结果的缓存键（queryPrometheusAlerts 无参，全局唯一） */
    public static final String ALERTS_CACHE_KEY = "prom:alerts";
    /** 可用日志主题列表的缓存键（getAvailableLogTopics 无参） */
    public static final String LOG_TOPICS_CACHE_KEY = "logs:topics";

    private static final ThreadLocal<DiagnosisContext> HOLDER = new ThreadLocal<>();

    private final long startNanos = System.nanoTime();
    private final Map<String, String> toolCache = new ConcurrentHashMap<>();
    private final Map<String, Object> objectCache = new ConcurrentHashMap<>();
    private final Consumer<ProgressEvent> progressSink;
    /**
     * 当前规划/执行轮次（0=编排前置阶段）。由 ReplanGuardHook 在 planner 每次被委派时 advanceRound()。
     * 编排在单一 diag-worker 线程同步执行（与第一阶段 ThreadLocal 假设一致），故 plain int 足够。
     */
    private int round = 0;

    private DiagnosisContext(Consumer<ProgressEvent> progressSink, String prewarmedAlertsJson) {
        this.progressSink = progressSink != null ? progressSink : e -> { };
        // 路由阶段已查到的活动告警作为缓存种子：Planner 首次调 queryPrometheusAlerts 直接命中
        if (prewarmedAlertsJson != null && !prewarmedAlertsJson.isEmpty()) {
            toolCache.put(ALERTS_CACHE_KEY, prewarmedAlertsJson);
        }
    }

    /**
     * 在当前线程开启诊断上下文。必须在诊断线程（diag-worker）内调用，并在 finally 中 {@link #end()}。
     *
     * @param progressSink        结构化进度回调（通常绑定到 SSE sink），可为 null
     * @param prewarmedAlertsJson 路由阶段已查询到的活动告警 JSON，作为缓存种子，可为 null
     */
    public static void begin(Consumer<ProgressEvent> progressSink, String prewarmedAlertsJson) {
        HOLDER.set(new DiagnosisContext(progressSink, prewarmedAlertsJson));
    }

    /** 当前线程绑定的诊断上下文；未开启时返回 null */
    public static DiagnosisContext current() {
        return HOLDER.get();
    }

    /** 当前线程是否处于诊断上下文中 */
    public static boolean isActive() {
        return HOLDER.get() != null;
    }

    /** 清理当前线程的诊断上下文（务必在 finally 调用，避免线程复用时脏读） */
    public static void end() {
        HOLDER.remove();
    }

    public String cacheGet(String key) {
        return key == null ? null : toolCache.get(key);
    }

    public void cachePut(String key, String value) {
        if (key != null && value != null) {
            toolCache.put(key, value);
        }
    }

    /** 缓存非字符串结果（如向量检索的 List<SearchResult>），按引用复用 */
    public Object cacheObjGet(String key) {
        return key == null ? null : objectCache.get(key);
    }

    public void cacheObjPut(String key, Object value) {
        if (key != null && value != null) {
            objectCache.put(key, value);
        }
    }

    /** 自诊断开始起的累计耗时（毫秒） */
    public long elapsedMs() {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 当前规划/执行轮次 */
    public int getRound() {
        return round;
    }

    /** 显式设置轮次（一般由 ReplanGuardHook 使用） */
    public void setRound(int round) {
        this.round = round;
    }

    /** 轮次自增并返回新值（planner 每被委派一次 = 一个规划轮次） */
    public int advanceRound() {
        return ++round;
    }

    /** 推送一个已构造好的进度事件；progressSink 异常不得影响主流程 */
    public void emit(ProgressEvent event) {
        if (event == null) {
            return;
        }
        try {
            progressSink.accept(event);
        } catch (RuntimeException ignored) {
            // 进度透出失败不应中断诊断
        }
    }

    /** 构造并推送一个工具进度事件，自动填充 elapsedMs */
    public void emitTool(String phase, String tool, String target, String detail, String text) {
        emitTool(phase, tool, target, detail, text, false);
    }

    /** 构造并推送一个工具进度事件，自动填充 elapsedMs、当前轮次与缓存命中标记 */
    public void emitTool(String phase, String tool, String target, String detail, String text, boolean cached) {
        emit(ProgressEvent.of(phase, tool, target, detail, text, elapsedMs(), cached, getRound()));
    }
}
