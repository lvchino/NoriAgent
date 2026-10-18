package org.example.intent;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.example.config.IntentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 影子模式意图分类调度器。
 *
 * <p>职责：在 /chat、/chat_stream 等普通聊天请求进入时，<b>异步</b>触发一次 Jev 分类，
 * 只把结果写入日志用于离线评估；<b>不修改任何执行链路</b>，也<b>不阻塞</b>聊天主流程。</p>
 *
 * <p>安全约束：</p>
 * <ul>
 *   <li>{@link #dispatchShadow(String, String, List)} 永不抛出——任何异常都在此吞掉，
 *       保证「影子分类失败或超时不能导致聊天失败」。</li>
 *   <li>使用有界队列 + 拒绝策略：当分类任务堆积时直接丢弃并计数，绝不无限扩张影响主进程。</li>
 *   <li>日志中只输出分类结果、耗时、失败原因，不输出 API Key、完整问题内容或历史消息原文。</li>
 * </ul>
 *
 * <p>本阶段不接入正式三路分流；即使 intent=DIAG_TASK/DOC_QA，也仍走原有 ReAct 链路。</p>
 */
@Component
public class ShadowIntentDispatcher {

    private static final Logger logger = LoggerFactory.getLogger(ShadowIntentDispatcher.class);

    private final IntentClassifier classifier;
    private final IntentProperties properties;

    /** 影子分类专用线程池；守护线程 + 有界队列 + 拒绝丢弃 */
    private ExecutorService shadowExecutor;

    /** 被线程池拒绝的任务计数，用于监控影子链路是否堆积 */
    private final AtomicInteger rejectedCount = new AtomicInteger();

    @Autowired
    public ShadowIntentDispatcher(IntentClassifier classifier, IntentProperties properties) {
        this.classifier = classifier;
        this.properties = properties;
    }

    @PostConstruct
    public void init() {
        if (!properties.isEnabled()) {
            logger.info("[intent] shadow classifier disabled (intent.classifier.enabled=false)");
            return;
        }
        if (!properties.isShadowMode()) {
            // 当前实现只支持影子模式；配置成 false 视为错误，退回影子模式并告警
            logger.warn("[intent] shadow-mode=false is not supported yet; forcing shadow mode");
        }
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            logger.warn("[intent] enabled but TYPESAFE_API_KEY is missing; every call will short-circuit as failed");
        }

        int poolSize = Math.max(1, properties.getAsyncPoolSize());
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "shadow-intent-worker");
            t.setDaemon(true);
            return t;
        };
        // 自定义拒绝策略：默认 DiscardPolicy 会静默丢弃任务而不抛异常，
        // 导致外层 catch(RejectedExecutionException) 不会触发、rejectedCount 永远为 0。
        // 这里直接在 handler 内部计数 + 日志，保证满载丢弃可观测。
        RejectedExecutionHandler countingDiscardHandler = (r, exec) -> {
            int dropped = rejectedCount.incrementAndGet();
            // 只在首次丢弃与每 32 次丢弃时告警，避免日志洪水
            if (dropped == 1 || (dropped & 0x1F) == 0) {
                logger.warn("[intent] shadow task discarded (queue full), total dropped={}", dropped);
            } else {
                logger.debug("[intent] shadow task discarded (queue full), total dropped={}", dropped);
            }
        };
        this.shadowExecutor = new ThreadPoolExecutor(
                poolSize, poolSize,
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                tf,
                countingDiscardHandler);
        logger.info("[intent] shadow classifier enabled (pool={}, threshold={}, timeoutMs={}, model={})",
                poolSize, properties.getLowConfidenceThreshold(), properties.getTimeoutMs(), properties.getModel());
    }

    @PreDestroy
    public void shutdown() {
        if (shadowExecutor != null) {
            shadowExecutor.shutdownNow();
        }
    }

    /**
     * 异步触发一次影子分类。
     *
     * @param sessionId 会话 ID（可为空，仅用于日志关联）
     * @param question  本轮用户问题
     * @param history   仅用于分类的少量历史消息，格式同 ChatController 内部历史
     */
    public void dispatchShadow(String sessionId, String question, List<Map<String, String>> history) {
        if (!properties.isEnabled()) {
            return;
        }
        if (shadowExecutor == null) {
            // 未 init（例如单元测试直接 new），退化为同步但仍不抛异常
            runClassification(sessionId, question, history);
            return;
        }
        try {
            // 复制一份 history 快照，避免主线程后续修改造成并发问题
            final List<Map<String, String>> snapshot = (history == null || history.isEmpty())
                    ? List.of()
                    : List.copyOf(history);
            shadowExecutor.execute(() -> runClassification(sessionId, question, snapshot));
        } catch (RejectedExecutionException e) {
            int dropped = rejectedCount.incrementAndGet();
            logger.warn("[intent] shadow task rejected, total dropped={}", dropped);
        } catch (RuntimeException e) {
            // 兜底：dispatch 本身永远不抛异常
            logger.warn("[intent] dispatch shadow task failed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * 同步执行分类 + 日志记录。为便于单元测试观察结果，返回本次的分类对象；
     * 生产调用方（executor 提交的 Runnable）忽略返回值。
     */
    IntentClassification runClassification(String sessionId, String question, List<Map<String, String>> history) {
        IntentClassification result;
        try {
            result = classifier.classify(question, history);
        } catch (RuntimeException e) {
            // classifier.classify 已声明不抛异常，此处再兜一层保险
            logger.warn("[intent] classifier threw unexpected runtime: {}", e.getClass().getSimpleName());
            return null;
        }
        logResult(sessionId, question, result);
        return result;
    }

    private void logResult(String sessionId, String question, IntentClassification r) {
        if (r == null) {
            return;
        }
        // 只记录长度而非问题原文，避免完整聊天内容进入日志
        int questionLen = question == null ? 0 : question.length();
        if (r.isFailed()) {
            logger.info("[SHADOW-INTENT] session={} qlen={} intent={} failed=true reason={} latencyMs={}",
                    safe(sessionId), questionLen, r.getIntent(), safe(r.getFailureReason()), r.getLatencyMs());
            return;
        }
        logger.info("[SHADOW-INTENT] session={} qlen={} intent={} confidence={} lowConfidence={} latencyMs={} model={}",
                safe(sessionId), questionLen, r.getIntent(),
                String.format("%.3f", r.getConfidence()),
                r.isLowConfidence(), r.getLatencyMs(), safe(r.getModel()));
    }

    private static String safe(String s) {
        return s == null ? "-" : s;
    }

    /** 供监控/测试读取：被拒绝的影子任务累计数量 */
    public int getRejectedCount() {
        return rejectedCount.get();
    }
}
