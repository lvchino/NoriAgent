package org.example.intent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次意图识别的结果。
 *
 * <p>不可变数据结构，包含：</p>
 * <ul>
 *   <li>已归一化到项目内枚举的 {@link IntentType}；</li>
 *   <li>Jev 返回的原始 choice 字符串、confidence 与 probabilities（用于离线评估）；</li>
 *   <li>是否为低置信度、是否调用失败、失败原因、耗时等旁路诊断字段。</li>
 * </ul>
 *
 * <p>影子模式下，本对象只用于日志与评估，不参与执行链路选择。</p>
 */
public final class IntentClassification {

    /** 归一化后的意图；失败或非法返回时为 {@link IntentType#UNKNOWN} */
    private final IntentType intent;

    /** Jev 原始返回的 choice 字符串（可能为 null / 非法值） */
    private final String rawChoice;

    /** Jev 返回的 confidence（0~1）；失败时为 0 */
    private final double confidence;

    /** Jev 返回的 probabilities 分布快照（只读，用于评估歧义） */
    private final Map<String, Double> probabilities;

    /** 是否被判定为低置信度（confidence < 阈值） */
    private final boolean lowConfidence;

    /** 是否调用失败（超时、HTTP 错误、非法响应体、非法 choice 等） */
    private final boolean failed;

    /** 失败原因短语，不含 API Key、不含完整聊天内容 */
    private final String failureReason;

    /** 本次分类耗时（毫秒），从发起调用到解析完成 */
    private final long latencyMs;

    /** Jev 回显的实际模型版本，例如 jev-1.13.0；失败时可能为 null */
    private final String model;

    private IntentClassification(Builder b) {
        this.intent = b.intent == null ? IntentType.UNKNOWN : b.intent;
        this.rawChoice = b.rawChoice;
        this.confidence = b.confidence;
        this.probabilities = b.probabilities == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(b.probabilities));
        this.lowConfidence = b.lowConfidence;
        this.failed = b.failed;
        this.failureReason = b.failureReason;
        this.latencyMs = b.latencyMs;
        this.model = b.model;
    }

    public static Builder builder() {
        return new Builder();
    }

    public IntentType getIntent() {
        return intent;
    }

    public String getRawChoice() {
        return rawChoice;
    }

    public double getConfidence() {
        return confidence;
    }

    public Map<String, Double> getProbabilities() {
        return probabilities;
    }

    public boolean isLowConfidence() {
        return lowConfidence;
    }

    public boolean isFailed() {
        return failed;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public String getModel() {
        return model;
    }

    /** 是否为「无法可靠判断」——失败、非法返回或低置信度都归入不确定，供离线评估使用 */
    public boolean isUncertain() {
        return failed || lowConfidence || intent == IntentType.UNKNOWN || intent == IntentType.CLARIFY;
    }

    public static final class Builder {
        private IntentType intent;
        private String rawChoice;
        private double confidence;
        private Map<String, Double> probabilities;
        private boolean lowConfidence;
        private boolean failed;
        private String failureReason;
        private long latencyMs;
        private String model;

        public Builder intent(IntentType v) { this.intent = v; return this; }
        public Builder rawChoice(String v) { this.rawChoice = v; return this; }
        public Builder confidence(double v) { this.confidence = v; return this; }
        public Builder probabilities(Map<String, Double> v) { this.probabilities = v; return this; }
        public Builder lowConfidence(boolean v) { this.lowConfidence = v; return this; }
        public Builder failed(boolean v) { this.failed = v; return this; }
        public Builder failureReason(String v) { this.failureReason = v; return this; }
        public Builder latencyMs(long v) { this.latencyMs = v; return this; }
        public Builder model(String v) { this.model = v; return this; }

        public IntentClassification build() {
            return new IntentClassification(this);
        }
    }
}
