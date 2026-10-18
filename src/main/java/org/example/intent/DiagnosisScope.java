package org.example.intent;

/**
 * 诊断任务的范围。
 *
 * <p>Jev 只负责意图分类（DOC_QA / LIVE_QA / DIAG_TASK / CLARIFY），
 * 服务名与诊断范围必须由 {@link DiagnosisScopeExtractor} 单独抽取并校验，
 * 避免把「模型返回的任意字符串」直接当作执行参数。</p>
 *
 * <p>当前版本支持两种范围：</p>
 * <ul>
 *   <li>{@link Mode#ALL_ACTIVE_ALERTS}：分析全部当前活动告警（等同原 /ai_ops 一键入口的语义）</li>
 *   <li>{@link Mode#SPECIFIC_SERVICE}：分析指定服务的当前活动告警</li>
 * </ul>
 *
 * <p>关键约束：{@link Mode#SPECIFIC_SERVICE} 无匹配告警时必须明确反馈「该服务当前没有活动告警」，
 * <b>不得</b>悄悄扩大为 {@link Mode#ALL_ACTIVE_ALERTS}。</p>
 */
public final class DiagnosisScope {

    public enum Mode {
        /** 分析全部当前活动告警 */
        ALL_ACTIVE_ALERTS,
        /** 分析指定服务的当前活动告警 */
        SPECIFIC_SERVICE
    }

    private final Mode mode;
    /** 仅当 mode=SPECIFIC_SERVICE 时有效；已经过 extractor 归一化（trim + 小写保留原样以便日志） */
    private final String serviceName;
    /** 抽取来源，用于日志与调试，例如 "keyword:all"、"service-list-match"、"regex:service-suffix" */
    private final String extractionSource;

    private DiagnosisScope(Mode mode, String serviceName, String extractionSource) {
        this.mode = mode;
        this.serviceName = serviceName;
        this.extractionSource = extractionSource;
    }

    public static DiagnosisScope allActiveAlerts(String extractionSource) {
        return new DiagnosisScope(Mode.ALL_ACTIVE_ALERTS, null, extractionSource);
    }

    public static DiagnosisScope specificService(String serviceName, String extractionSource) {
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank for SPECIFIC_SERVICE scope");
        }
        return new DiagnosisScope(Mode.SPECIFIC_SERVICE, serviceName.trim(), extractionSource);
    }

    public Mode getMode() {
        return mode;
    }

    public String getServiceName() {
        return serviceName;
    }

    public String getExtractionSource() {
        return extractionSource;
    }

    public boolean isAllActiveAlerts() {
        return mode == Mode.ALL_ACTIVE_ALERTS;
    }

    public boolean isSpecificService() {
        return mode == Mode.SPECIFIC_SERVICE;
    }

    @Override
    public String toString() {
        return mode == Mode.SPECIFIC_SERVICE
                ? "DiagnosisScope{SPECIFIC_SERVICE, service='" + serviceName + "', src='" + extractionSource + "'}"
                : "DiagnosisScope{ALL_ACTIVE_ALERTS, src='" + extractionSource + "'}";
    }
}
