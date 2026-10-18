package org.example.service;

import com.alibaba.cloud.ai.graph.OverAllState;
import org.example.dto.OpsExperience;
import org.example.intent.DiagnosisScope;

import java.util.List;

/**
 * 诊断任务执行结果。
 *
 * <p>统一封装三种终态：</p>
 * <ul>
 *   <li>{@link Status#SUCCESS}：多 Agent 编排完成，产出完整报告</li>
 *   <li>{@link Status#NO_MATCHING_ALERTS}：指定服务当前没有活动告警，明确反馈，
 *       <b>不</b>悄悄扩大为全量告警</li>
 *   <li>{@link Status#FAILED}：编排失败、工具查询失败或未提取到最终报告</li>
 * </ul>
 */
public final class DiagnosisOutcome {

    public enum Status { SUCCESS, NO_MATCHING_ALERTS, FAILED }

    private final Status status;
    /** SUCCESS / NO_MATCHING_ALERTS 时的最终文本（Markdown 报告或明确反馈） */
    private final String reportText;
    /** SUCCESS 时的多 Agent 状态，便于调用方复用；其它状态为 null */
    private final OverAllState state;
    /** FAILED 时的失败原因短语；不含堆栈、不含敏感运维数据 */
    private final String failureReason;
    /** 本次执行使用的范围，便于日志与前端展示 */
    private final DiagnosisScope scope;
    /** SUCCESS 时由报告抽取的经验草稿，供前端确认后沉淀；其它状态为空列表 */
    private final List<OpsExperience> experienceDrafts;

    private DiagnosisOutcome(Status status, String reportText, OverAllState state, String failureReason,
                             DiagnosisScope scope, List<OpsExperience> experienceDrafts) {
        this.status = status;
        this.reportText = reportText;
        this.state = state;
        this.failureReason = failureReason;
        this.scope = scope;
        this.experienceDrafts = experienceDrafts == null ? List.of() : experienceDrafts;
    }

    public static DiagnosisOutcome success(String reportText, OverAllState state, DiagnosisScope scope) {
        return success(reportText, state, scope, List.of());
    }

    /** SUCCESS 且携带经验草稿（供前端弹窗确认后沉淀为可复用经验） */
    public static DiagnosisOutcome success(String reportText, OverAllState state, DiagnosisScope scope,
                                           List<OpsExperience> experienceDrafts) {
        return new DiagnosisOutcome(Status.SUCCESS, reportText, state, null, scope, experienceDrafts);
    }

    public static DiagnosisOutcome noMatchingAlerts(String reportText, DiagnosisScope scope) {
        return new DiagnosisOutcome(Status.NO_MATCHING_ALERTS, reportText, null, null, scope, List.of());
    }

    public static DiagnosisOutcome failed(String failureReason, DiagnosisScope scope) {
        return new DiagnosisOutcome(Status.FAILED, null, null, failureReason, scope, List.of());
    }

    public Status getStatus() {
        return status;
    }

    public String getReportText() {
        return reportText;
    }

    public OverAllState getState() {
        return state;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public DiagnosisScope getScope() {
        return scope;
    }

    /** SUCCESS 时由报告抽取的经验草稿；其它状态为空列表，绝不为 null */
    public List<OpsExperience> getExperienceDrafts() {
        return experienceDrafts;
    }

    public boolean isSuccess() {
        return status == Status.SUCCESS;
    }

    public boolean isNoMatchingAlerts() {
        return status == Status.NO_MATCHING_ALERTS;
    }

    public boolean isFailed() {
        return status == Status.FAILED;
    }
}
