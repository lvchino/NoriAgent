package org.example.service;

import org.example.dto.OpsExperience;
import org.example.intent.DiagnosisScope;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DiagnosisExperienceExtractor} 单元测试。
 *
 * <p>验证从《告警分析报告》固定模板 + 诊断范围抽取可编辑经验草稿的行为：</p>
 * <ul>
 *   <li>单故障：字段（告警类型/服务/症状/日志证据/根因/处置/预期效果）正确抽取；</li>
 *   <li>多故障：按序号把「根因分析N」与「处理方案执行N」正确配对，产出多条草稿；</li>
 *   <li>全量范围：服务名从报告「受影响服务」解析；</li>
 *   <li>空报告 / 无根因分析章节：返回空列表，绝不返回 null。</li>
 * </ul>
 */
class DiagnosisExperienceExtractorTest {

    private final DiagnosisExperienceExtractor extractor = new DiagnosisExperienceExtractor();

    private static final String SINGLE_FAULT_REPORT = """
            # 告警分析报告

            ---

            ## 📋 活跃告警清单

            | 告警名称 | 级别 | 目标服务 | 状态 |
            |---------|------|----------|------|
            | HighCPUUsage | critical | payment-service | 活跃 |

            ---

            ## 🔍 告警根因分析1 - HighCPUUsage

            ### 告警详情
            - **告警级别**: critical
            - **受影响服务**: payment-service
            - **持续时间**: 25分钟

            ### 症状描述
            CPU 使用率 92% 持续 25 分钟

            ### 日志证据
            application-logs 中未发现 payment-service 的 ERROR/FATAL 日志

            ### 根因结论
            JVM 内部存在死循环导致 CPU 打满

            ---

            ## 🛠️ 处理方案执行1 - HighCPUUsage

            ### 已执行的排查步骤
            1. jstack 抓取线程快照
            2. 定位热点方法调用栈

            ### 处理建议
            限流批处理任务并扩容一个副本

            ### 预期效果
            CPU 回落至 45%，告警恢复

            ---

            ## 📊 结论

            ### 整体评估
            单点 CPU 告警，已定位根因。
            """;

    @Test
    void extractSingleFaultDraft() {
        DiagnosisScope scope = DiagnosisScope.specificService("payment-service", "service-list-match");

        List<OpsExperience> drafts = extractor.extract(SINGLE_FAULT_REPORT, scope);

        assertEquals(1, drafts.size());
        OpsExperience d = drafts.get(0);
        assertEquals("HighCPUUsage", d.getAlertType());
        assertEquals("payment-service", d.getService());
        assertTrue(d.getSymptom().contains("CPU 使用率 92%"), "症状应抽自「症状描述」");
        assertTrue(d.getLogEvidence().contains("ERROR/FATAL"), "日志证据应抽自「日志证据」");
        assertTrue(d.getRootCause().contains("死循环"), "根因应抽自「根因结论」");
        assertTrue(d.getAction().contains("jstack"), "处置动作应含排查步骤");
        assertTrue(d.getAction().contains("限流批处理任务"), "处置动作应含处理建议");
        assertTrue(d.getOutcome().contains("45%"), "结果应抽自「预期效果」");
        assertEquals("ai_ops_diagnosis", d.getSource());
        assertNotNull(d.getApplicableCondition());
    }

    @Test
    void allActiveAlertsScopeResolvesServiceFromReport() {
        DiagnosisScope scope = DiagnosisScope.allActiveAlerts("keyword:all");

        List<OpsExperience> drafts = extractor.extract(SINGLE_FAULT_REPORT, scope);

        assertEquals(1, drafts.size());
        assertEquals("payment-service", drafts.get(0).getService(),
                "全量范围下服务名应从报告「受影响服务」解析");
    }

    @Test
    void extractMultipleFaultsPairsAnalysisWithExecutionByIndex() {
        String report = """
                # 告警分析报告

                ## 🔍 告警根因分析1 - HighCPUUsage

                ### 告警详情
                - **受影响服务**: payment-service

                ### 症状描述
                CPU 92%

                ### 根因结论
                死循环

                ## 🛠️ 处理方案执行1 - HighCPUUsage

                ### 处理建议
                限流并扩容

                ### 预期效果
                CPU 回落

                ## 🔍 告警根因分析2 - HighMemoryUsage

                ### 告警详情
                - **受影响服务**: order-service

                ### 症状描述
                内存 91%

                ### 根因结论
                内存泄漏

                ## 🛠️ 处理方案执行2 - HighMemoryUsage

                ### 处理建议
                重启并加堆内存

                ### 预期效果
                OOM 不再发生
                """;

        List<OpsExperience> drafts = extractor.extract(report, DiagnosisScope.allActiveAlerts("keyword:all"));

        assertEquals(2, drafts.size());
        OpsExperience cpu = drafts.get(0);
        OpsExperience mem = drafts.get(1);
        assertEquals("HighCPUUsage", cpu.getAlertType());
        assertEquals("payment-service", cpu.getService());
        assertEquals("死循环", cpu.getRootCause());
        assertEquals("限流并扩容", cpu.getAction(), "应按序号配对到执行1");
        assertEquals("HighMemoryUsage", mem.getAlertType());
        assertEquals("order-service", mem.getService());
        assertEquals("内存泄漏", mem.getRootCause());
        assertEquals("重启并加堆内存", mem.getAction(), "应按序号配对到执行2");
    }

    @Test
    void blankReportReturnsEmptyList() {
        assertTrue(extractor.extract(null, DiagnosisScope.allActiveAlerts("keyword:all")).isEmpty());
        assertTrue(extractor.extract("", DiagnosisScope.allActiveAlerts("keyword:all")).isEmpty());
        assertTrue(extractor.extract("   \n  ", DiagnosisScope.allActiveAlerts("keyword:all")).isEmpty());
    }

    @Test
    void reportWithoutAnalysisSectionReturnsEmptyList() {
        String noMatching = """
                # 告警分析报告

                ## 📋 活跃告警清单

                服务 payment-service 当前没有活动告警。

                ## 📊 结论

                ### 整体评估
                未匹配到告警，未启动编排。
                """;

        List<OpsExperience> drafts = extractor.extract(
                noMatching, DiagnosisScope.specificService("payment-service", "service-list-match"));

        assertTrue(drafts.isEmpty(), "无「告警根因分析」章节时不应产出草稿");
    }

    @Test
    void missingSubsectionsLeaveFieldsNull() {
        String partial = """
                ## 🔍 告警根因分析1 - SlowResponse

                ### 症状描述
                P99 4.2 秒
                """;

        List<OpsExperience> drafts = extractor.extract(
                partial, DiagnosisScope.specificService("user-service", "service-list-match"));

        assertEquals(1, drafts.size());
        OpsExperience d = drafts.get(0);
        assertEquals("SlowResponse", d.getAlertType());
        assertEquals("user-service", d.getService());
        assertEquals("P99 4.2 秒", d.getSymptom());
        assertNull(d.getRootCause(), "缺失章节应留空，交由前端补全");
        assertNull(d.getAction());
    }

    @Test
    void metricsEvidenceExtractedFromSymptomAndAlertDetail() {
        DiagnosisScope scope = DiagnosisScope.specificService("payment-service", "service-list-match");

        List<OpsExperience> drafts = extractor.extract(SINGLE_FAULT_REPORT, scope);

        assertEquals(1, drafts.size());
        String me = drafts.get(0).getMetricsEvidence();
        assertNotNull(me, "应从症状/告警详情提取指标证据");
        assertTrue(me.contains("92%"), "指标证据应含数值行: " + me);
    }

    @Test
    void emojiInValuesIsNormalized() {
        String report = """
                ## 🔍 告警根因分析1 - DiskPressure

                ### 症状描述
                🔥 磁盘使用率 95%

                ### 根因结论
                日志堆积
                """;

        List<OpsExperience> drafts = extractor.extract(
                report, DiagnosisScope.specificService("node-1", "service-list-match"));

        assertEquals(1, drafts.size());
        assertEquals("磁盘使用率 95%", drafts.get(0).getSymptom(), "值首的装饰 emoji 应被归一剥离");
    }

    @Test
    void nearEmptyDraftIsDropped() {
        String report = """
                ## 🔍 告警根因分析1 - UnknownIssue

                ### 日志证据
                暂无有效日志
                """;

        List<OpsExperience> drafts = extractor.extract(
                report, DiagnosisScope.specificService("svc-x", "service-list-match"));

        assertTrue(drafts.isEmpty(), "症状/根因/处置全空的近空草稿应被丢弃，避免前端弹空卡");
    }
}
