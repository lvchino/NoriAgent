package org.example.service;

import org.example.agent.tool.QueryMetricsTools;
import org.example.intent.DiagnosisScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AiOpsService 诊断范围行为测试。
 *
 * <p>验证「接收用户任务目标」而非固定提示词后的关键约束：</p>
 * <ul>
 *   <li>任务提示词严格区分「全部活动告警」与「指定服务活动告警」；</li>
 *   <li>指定服务预检：有匹配告警 / 无匹配告警 / 查询失败三种分支；</li>
 *   <li>指定服务无匹配告警时返回 {@link DiagnosisOutcome.Status#NO_MATCHING_ALERTS}，
 *       <b>不</b>启动多 Agent 编排，也<b>不</b>悄悄扩大为全量告警。</li>
 * </ul>
 *
 * <p>不依赖真实 Prometheus / DashScope：QueryMetricsTools 使用 Mock，
 * 无匹配告警分支在预检阶段即返回，不会触达大模型。</p>
 */
class AiOpsServiceTest {

    private AiOpsService aiOpsService;
    private QueryMetricsTools queryMetricsTools;

    @BeforeEach
    void setUp() {
        aiOpsService = new AiOpsService();
        queryMetricsTools = mock(QueryMetricsTools.class);
        // AiOpsService 使用字段注入，测试中通过反射注入 Mock 工具
        ReflectionTestUtils.setField(aiOpsService, "queryMetricsTools", queryMetricsTools);
    }

    // ==================== 任务提示词 ====================

    @Test
    void taskPromptForAllAlertsShouldCoverAllFiringAlerts() {
        String prompt = aiOpsService.buildTaskPrompt(DiagnosisScope.allActiveAlerts("keyword:all"));
        assertTrue(prompt.contains("全部当前活动告警"));
        assertFalse(prompt.contains("严格限定为服务"), "全量任务不应带指定服务限定");
    }

    @Test
    void taskPromptForSpecificServiceShouldRestrictScope() {
        String prompt = aiOpsService.buildTaskPrompt(
                DiagnosisScope.specificService("payment-service", "service-list-match"));
        assertTrue(prompt.contains("payment-service"));
        assertTrue(prompt.contains("严格限定为服务"));
        assertTrue(prompt.contains("禁止扩大到其它服务或全量告警"),
                "提示词必须显式禁止 Planner 自行扩散范围");
    }

    // ==================== 编排提示词（止血与提速）====================

    @Test
    void plannerPromptShouldNotReferenceRecordExperienceTool() {
        String prompt = ReflectionTestUtils.invokeMethod(aiOpsService, "buildPlannerPrompt");
        assertTrue(prompt != null && !prompt.isEmpty());
        assertFalse(prompt.contains("recordOpsExperienceCandidate"),
                "经验沉淀已移出调查循环，Planner 提示词不得再引导调用 recordOpsExperienceCandidate");
        assertTrue(prompt.contains("decision=FINISH"),
                "提示词应引导证据充分时立即 FINISH，避免 replan 全量重查");
    }

    @Test
    void supervisorPromptShouldForbidRedundantRedelegation() {
        String prompt = ReflectionTestUtils.invokeMethod(aiOpsService, "buildSupervisorSystemPrompt");
        assertTrue(prompt != null && !prompt.isEmpty());
        assertTrue(prompt.contains("禁止重复委派"),
                "Supervisor 提示词应禁止一轮后重复委派做全量重查");
    }

    @Test
    void plannerAndSupervisorPromptsShouldCarryReplanConvergenceClause() {
        String planner = ReflectionTestUtils.invokeMethod(aiOpsService, "buildPlannerPrompt");
        String supervisor = ReflectionTestUtils.invokeMethod(aiOpsService, "buildSupervisorSystemPrompt");
        assertTrue(planner != null && planner.contains("最大再规划轮次上限"),
                "Planner 提示词应含 Replan 硬上限收敛话术，与 ReplanGuardHook 软硬配合");
        assertTrue(supervisor != null && supervisor.contains("最大再规划轮次上限"),
                "Supervisor 提示词应含 Replan 硬上限收敛话术");
    }

    @Test
    void plannerPromptShouldEncodeExperienceDrivenShortCircuitAndQuickReport() {
        String prompt = ReflectionTestUtils.invokeMethod(aiOpsService, "buildPlannerPrompt");
        assertTrue(prompt != null && !prompt.isEmpty());
        // 高相关度判定（可验证）+ 保留实时核验 + 命中后跳过内部文档检索
        assertTrue(prompt.contains("alertTypeMatched") && prompt.contains("serviceMatched"),
                "应给出可验证的高相关度判定标准");
        assertTrue(prompt.contains("核验"), "必须保留实时核验以防误诊");
        assertTrue(prompt.contains("queryInternalDocs"), "应指示命中经验并核验吻合后跳过内部文档检索");
        // 差异化篇幅与快报模式
        assertTrue(prompt.contains("2000 字"), "未知故障报告应限篇幅以提速");
        assertTrue(prompt.contains("已知问题快报"), "应含已知问题快报模式");
    }

    // ==================== 指定服务预检 ====================

    @Test
    void preFlightShouldFindMatchingAlertsForService() {
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("""
                {"success":true,"alerts":[
                  {"alert_name":"HighCpu","description":"payment-service CPU 使用率超过 90%"},
                  {"alert_name":"HighMem","description":"order-service 内存告警"}
                ]}
                """);
        AiOpsService.PreFlightResult r = aiOpsService.preFlightCheckForService("payment-service");
        assertFalse(r.queryFailed);
        assertEquals(1, r.matchingAlerts.size(), "只应匹配 payment-service 的告警");
    }

    @Test
    void preFlightShouldReturnEmptyWhenNoMatchingAlerts() {
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("""
                {"success":true,"alerts":[
                  {"alert_name":"HighMem","description":"order-service 内存告警"}
                ]}
                """);
        AiOpsService.PreFlightResult r = aiOpsService.preFlightCheckForService("payment-service");
        assertFalse(r.queryFailed);
        assertTrue(r.matchingAlerts.isEmpty(), "无匹配告警时列表必须为空，而不是回退到全量");
    }

    @Test
    void preFlightShouldMarkQueryFailedWhenPrometheusReturnsFalse() {
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":false,\"message\":\"prometheus down\"}");
        AiOpsService.PreFlightResult r = aiOpsService.preFlightCheckForService("payment-service");
        assertTrue(r.queryFailed);
    }

    // ==================== 诊断任务终态 ====================

    @Test
    void executeDiagnosisTaskShouldReturnNoMatchingAlertsWithoutExpandingScope() throws Exception {
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("""
                {"success":true,"alerts":[
                  {"alert_name":"HighMem","description":"order-service 内存告警"}
                ]}
                """);
        DiagnosisScope scope = DiagnosisScope.specificService("payment-service", "service-list-match");

        // chatModel / toolCallbacks 传 null：无匹配告警分支必须在预检阶段返回，不触达多 Agent 编排
        DiagnosisOutcome outcome = aiOpsService.executeDiagnosisTask(null, null, scope);

        assertTrue(outcome.isNoMatchingAlerts());
        assertEquals(DiagnosisOutcome.Status.NO_MATCHING_ALERTS, outcome.getStatus());
        assertTrue(outcome.getReportText().contains("payment-service"));
        assertTrue(outcome.getReportText().contains("没有活动告警"));
        assertTrue(outcome.getReportText().contains("未"), "报告必须明确说明未扩大到全量");
        assertEquals(scope, outcome.getScope(), "返回的 scope 必须仍是用户指定的服务");
    }

    @Test
    void executeDiagnosisTaskShouldFailWhenPreFlightQueryFails() throws Exception {
        when(queryMetricsTools.queryPrometheusAlerts()).thenReturn("{\"success\":false,\"message\":\"prometheus down\"}");
        DiagnosisScope scope = DiagnosisScope.specificService("payment-service", "service-list-match");

        DiagnosisOutcome outcome = aiOpsService.executeDiagnosisTask(null, null, scope);

        assertTrue(outcome.isFailed());
        assertTrue(outcome.getReportText() == null);
        assertTrue(outcome.getFailureReason().contains("payment-service"));
    }

    @Test
    void executeDiagnosisTaskShouldFailOnNullScope() throws Exception {
        DiagnosisOutcome outcome = aiOpsService.executeDiagnosisTask(null, null, null);
        assertTrue(outcome.isFailed());
    }
}
