package org.example.router;

import org.example.intent.IntentClassification;
import org.example.intent.IntentType;

/**
 * 一次路由执行的结果元数据。
 *
 * <p>用于统一三条链路的会话历史保存、日志记录与前端可选展示。
 * 不包含完整聊天内容，只保留路由决策与执行状态。</p>
 */
public final class RoutingResult {

    /** 实际执行的链路 */
    public enum Chain { DOC_QA, LIVE_QA, DIAG_TASK, CLARIFY, FALLBACK }

    private final Chain chain;
    /** 最终用于路由的意图（已含降级决策） */
    private final IntentType routedIntent;
    /** 原始分类结果（可能为 null，例如路由关闭时） */
    private final IntentClassification classification;
    /** 是否发生了降级（Jev 失败/超时/低置信度/UNKNOWN） */
    private final boolean degraded;
    /** 降级或失败原因短语 */
    private final String reason;
    /** 完整答案（用于会话历史） */
    private final String fullAnswer;
    /** 是否执行成功 */
    private final boolean success;

    private RoutingResult(Builder b) {
        this.chain = b.chain;
        this.routedIntent = b.routedIntent;
        this.classification = b.classification;
        this.degraded = b.degraded;
        this.reason = b.reason;
        this.fullAnswer = b.fullAnswer;
        this.success = b.success;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Chain getChain() {
        return chain;
    }

    public IntentType getRoutedIntent() {
        return routedIntent;
    }

    public IntentClassification getClassification() {
        return classification;
    }

    public boolean isDegraded() {
        return degraded;
    }

    public String getReason() {
        return reason;
    }

    public String getFullAnswer() {
        return fullAnswer;
    }

    public boolean isSuccess() {
        return success;
    }

    public static final class Builder {
        private Chain chain;
        private IntentType routedIntent;
        private IntentClassification classification;
        private boolean degraded;
        private String reason;
        private String fullAnswer;
        private boolean success = true;

        public Builder chain(Chain v) { this.chain = v; return this; }
        public Builder routedIntent(IntentType v) { this.routedIntent = v; return this; }
        public Builder classification(IntentClassification v) { this.classification = v; return this; }
        public Builder degraded(boolean v) { this.degraded = v; return this; }
        public Builder reason(String v) { this.reason = v; return this; }
        public Builder fullAnswer(String v) { this.fullAnswer = v; return this; }
        public Builder success(boolean v) { this.success = v; return this; }

        public RoutingResult build() {
            return new RoutingResult(this);
        }
    }
}
