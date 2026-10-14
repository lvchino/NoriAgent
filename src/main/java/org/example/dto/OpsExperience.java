package org.example.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 运维经验记录
 * 独立于普通知识库文档的经验实体：只有已确认（CONFIRMED）的处理结果才作为"有效经验"被检索注入；
 * Agent 自动生成的诊断只能落为候选（CANDIDATE），需人工确认后升级。
 */
@Setter
@Getter
@NoArgsConstructor
public class OpsExperience {

    /**
     * 经验状态机：
     * CANDIDATE - 候选（Agent 自动生成或人工录入但未经确认，不能作为已验证根因/处置方案使用）
     * CONFIRMED - 已确认（人工确认处理结果有效，检索时默认只返回该状态）
     * REJECTED  - 已驳回（确认流程中判定无效）
     * EXPIRED   - 已失效（环境变更、方案过期等，主动隔离，不再参与检索）
     */
    public enum Status {
        CANDIDATE, CONFIRMED, REJECTED, EXPIRED
    }

    /** 稳定 ID（创建时生成，之后不变） */
    private String id;

    /** 事件/告警类型，如 HighCPUUsage、OOMKilled */
    private String alertType;

    /** 服务或资源，如 payment-service、pod-payment-service-xxx */
    private String service;

    /** 症状描述 */
    private String symptom;

    /** 关键指标证据（如 CPU 92% 持续 25 分钟） */
    private String metricsEvidence;

    /** 关键日志证据（入库前已脱敏） */
    private String logEvidence;

    /** 确认的根因（仅 CONFIRMED 状态下具有参考价值） */
    private String rootCause;

    /** 实际处理动作 */
    private String action;

    /** 处理结果 */
    private String outcome;

    /** 适用条件（用于回答时标注经验的适用边界，避免跨服务/跨场景误用） */
    private String applicableCondition;

    /** 来源：ai_ops_agent（Agent 沉淀）/ manual（人工录入）/ import 等 */
    private String source;

    /** 状态 */
    private Status status = Status.CANDIDATE;

    /** 创建时间（ISO-8601） */
    private String createdAt;

    /** 最近更新时间（ISO-8601） */
    private String updatedAt;

    /** 确认时间（ISO-8601，未确认为空） */
    private String confirmedAt;

    /** 确认/修订备注 */
    private String note;
}
