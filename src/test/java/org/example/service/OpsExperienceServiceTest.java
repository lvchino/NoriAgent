package org.example.service;

import org.example.config.HybridSearchProperties;
import org.example.config.OpsExperienceProperties;
import org.example.dto.KeywordChunk;
import org.example.dto.OpsExperience;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运维经验记忆服务单元测试
 * 覆盖：启动后恢复、候选转已确认、相似经验召回、重复案例合并、修订/失效/驳回/删除、
 * 敏感信息脱敏、与内部文档知识库的数据隔离
 */
class OpsExperienceServiceTest {

    @TempDir
    Path tempDir;

    private OpsExperienceProperties properties;
    private OpsExperienceService service;

    @BeforeEach
    void setUp() {
        properties = new OpsExperienceProperties();
        properties.setStorePath(tempDir.resolve("ops-experience.json").toString());
        properties.setDuplicateSimilarityThreshold(0.8);
        properties.setSensitiveMaskEnabled(true);
        service = new OpsExperienceService(properties);
        service.init();
    }

    private OpsExperience draft(String alertType, String serviceName, String symptom) {
        OpsExperience exp = new OpsExperience();
        exp.setAlertType(alertType);
        exp.setService(serviceName);
        exp.setSymptom(symptom);
        exp.setMetricsEvidence("CPU 92% 持续 25 分钟");
        exp.setLogEvidence("level:ERROR 高占用进程 java pid=1234");
        exp.setRootCause("批处理任务未限流导致 CPU 打满");
        exp.setAction("限流批处理任务并扩容一个副本");
        exp.setOutcome("CPU 回落至 45%，告警恢复");
        exp.setApplicableCondition("适用于生产环境 payment-service 批处理窗口期");
        exp.setSource("manual");
        return exp;
    }

    @Test
    void agentGeneratedDiagnosisShouldOnlyBeCandidate() {
        OpsExperienceService.SaveResult result =
                service.saveCandidate(draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟"));

        OpsExperience saved = result.getExperience();
        assertFalse(result.isDeduplicated());
        assertNotNull(saved.getId());
        assertEquals(OpsExperience.Status.CANDIDATE, saved.getStatus(),
                "Agent/未确认录入只能是候选经验，不能直接成为已验证经验");
        assertNotNull(saved.getCreatedAt());

        // 默认检索（只要有效经验）不返回候选
        List<OpsExperienceService.ExperienceMatch> matches = service.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 3, false);
        assertTrue(matches.isEmpty(), "候选经验不应作为有效经验被默认检索返回");

        // 显式要求时可见候选，但必须带未确认标记
        matches = service.search("HighCPUUsage", "payment-service", "CPU 使用率过高", 3, true);
        assertEquals(1, matches.size());
        assertFalse(matches.get(0).isConfirmed());
    }

    @Test
    void confirmShouldPromoteCandidateToEffectiveExperience() {
        String id = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();

        OpsExperience confirmed = service.confirm(id, "复盘会确认可用");

        assertEquals(OpsExperience.Status.CONFIRMED, confirmed.getStatus());
        assertNotNull(confirmed.getConfirmedAt());

        List<OpsExperienceService.ExperienceMatch> matches = service.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 3, false);
        assertEquals(1, matches.size());
        assertTrue(matches.get(0).isConfirmed());
    }

    /**
     * 前端诊断沉淀入口（confirm-save）的语义：人工核对后提交的草稿
     * 经「saveCandidate → confirm」一步落为 CONFIRMED，且能被默认检索（重复故障）召回。
     */
    @Test
    void humanSubmittedDraftShouldBeConfirmedAndReusable() {
        OpsExperience draft = draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟");
        draft.setSource("ai_ops_diagnosis");

        OpsExperienceService.SaveResult saved = service.saveCandidate(draft);
        OpsExperience confirmed = service.confirm(saved.getExperience().getId(), "前端诊断沉淀确认");

        assertEquals(OpsExperience.Status.CONFIRMED, confirmed.getStatus());
        assertNotNull(confirmed.getConfirmedAt());

        List<OpsExperienceService.ExperienceMatch> reuse = service.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 3, false);
        assertEquals(1, reuse.size(), "一键沉淀后应能被默认检索（只召回 CONFIRMED）命中");
        assertTrue(reuse.get(0).isConfirmed());
    }

    @Test
    void experienceShouldSurviveRestart() {
        String id = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();
        service.confirm(id, null);

        // 模拟应用重启：新实例从持久化文件恢复
        OpsExperienceService restarted = new OpsExperienceService(properties);
        restarted.init();

        assertTrue(restarted.get(id).isPresent(), "重启后经验必须仍可检索");
        assertEquals(OpsExperience.Status.CONFIRMED, restarted.get(id).get().getStatus());
        List<OpsExperienceService.ExperienceMatch> matches = restarted.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 3, false);
        assertEquals(1, matches.size());
        assertEquals(id, matches.get(0).getExperience().getId());
    }

    @Test
    void searchShouldPreferMatchingAlertTypeAndService() {
        String cpuId = service.saveCandidate(draft(
                "HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();
        String memId = service.saveCandidate(draft(
                "HighMemoryUsage", "order-service", "内存使用率 91%，JVM 堆内存溢出 OOMKilled")).getExperience().getId();
        service.confirm(cpuId, null);
        service.confirm(memId, null);

        List<OpsExperienceService.ExperienceMatch> matches = service.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 3, false);

        assertEquals(2, matches.size());
        OpsExperienceService.ExperienceMatch top = matches.get(0);
        assertEquals(cpuId, top.getExperience().getId(), "告警类型与服务精确匹配的经验应排最前");
        assertTrue(top.isAlertTypeMatched());
        assertTrue(top.isServiceMatched());
        assertFalse(matches.get(1).isAlertTypeMatched());
    }

    @Test
    void duplicateCaseShouldBeMergedNotDuplicated() {
        OpsExperienceService.SaveResult first = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟"));
        OpsExperience secondDraft = draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟");
        secondDraft.setRootCause("更新后的根因：定时任务叠加流量高峰");
        OpsExperienceService.SaveResult second = service.saveCandidate(secondDraft);

        assertTrue(second.isDeduplicated(), "同告警类型+同服务+相似症状应判定为重复案例");
        assertEquals(first.getExperience().getId(), second.getExperience().getId());
        assertEquals(1, service.count(), "重复案例不应新增记录");
        assertEquals("更新后的根因：定时任务叠加流量高峰",
                second.getExperience().getRootCause(), "重复案例应合并更新内容");
    }

    @Test
    void differentSymptomShouldNotBeDeduplicated() {
        service.saveCandidate(draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟"));
        OpsExperienceService.SaveResult second = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "序列化死循环导致单核打满，线程栈集中在 JSON 序列化"));

        assertFalse(second.isDeduplicated(), "症状差异大的案例不应误合并");
        assertEquals(2, service.count());
    }

    @Test
    void reviseShouldUpdateContentWithoutChangingStatus() {
        String id = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();

        OpsExperience patch = new OpsExperience();
        patch.setRootCause("修订后的根因：正则回溯导致 CPU 飙升");
        OpsExperience revised = service.revise(id, patch);

        assertEquals("修订后的根因：正则回溯导致 CPU 飙升", revised.getRootCause());
        assertEquals(OpsExperience.Status.CANDIDATE, revised.getStatus());
        assertEquals("限流批处理任务并扩容一个副本", revised.getAction(), "未提交字段保持原值");
    }

    @Test
    void expireShouldIsolateExperienceFromSearch() {
        String id = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();
        service.confirm(id, null);

        service.expire(id, "架构升级后处置方案过期");

        assertEquals(OpsExperience.Status.EXPIRED, service.get(id).get().getStatus());
        assertTrue(service.search("HighCPUUsage", "payment-service", "CPU 使用率过高", 3, true).isEmpty(),
                "失效经验必须被隔离，即使显式包含候选也不返回");
        assertThrows(IllegalStateException.class, () -> service.confirm(id, null),
                "失效经验不能直接确认");
    }

    @Test
    void rejectAndDeleteShouldWork() {
        String id = service.saveCandidate(
                draft("HighCPUUsage", "payment-service", "CPU 使用率 92% 持续 25 分钟")).getExperience().getId();

        service.reject(id, "诊断依据不足");
        assertEquals(OpsExperience.Status.REJECTED, service.get(id).get().getStatus());
        assertTrue(service.search("HighCPUUsage", "payment-service", "CPU 使用率过高", 3, true).isEmpty());

        assertTrue(service.delete(id));
        assertTrue(service.get(id).isEmpty());
        assertEquals(0, service.count());
        assertFalse(service.delete(id), "重复删除应返回 false");
    }

    @Test
    void sensitiveCredentialsShouldBeMaskedBeforePersist() {
        OpsExperience draft = draft("ServiceUnavailable", "gateway", "网关 503，鉴权服务超时");
        draft.setLogEvidence("login failed password=Sup3rSecret token: abc123def " +
                "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkw.qwertzuiop1234567");
        String id = service.saveCandidate(draft).getExperience().getId();

        String savedLog = service.get(id).get().getLogEvidence();
        assertFalse(savedLog.contains("Sup3rSecret"), "密码不能入库");
        assertFalse(savedLog.contains("eyJhbGciOiJIUzI1NiJ9"), "JWT 不能入库");
        assertTrue(savedLog.contains("***MASKED***"));

        // 持久化文件中同样不能出现明文凭据
        OpsExperienceService restarted = new OpsExperienceService(properties);
        restarted.init();
        assertFalse(restarted.get(id).get().getLogEvidence().contains("Sup3rSecret"));
    }

    @Test
    void experienceAndInternalDocsShouldStayIsolated() {
        // 内部文档知识库（独立的关键词索引与存储文件）
        HybridSearchProperties docProps = new HybridSearchProperties();
        docProps.setKeywordIndexPath(tempDir.resolve("keyword-index.json").toString());
        KeywordIndexService docIndex = new KeywordIndexService(docProps);
        docIndex.init();
        docIndex.upsertChunks(List.of(new KeywordChunk(
                "doc-chunk-1",
                "HighCPUUsage payment-service CPU 使用率过高 处理手册",
                "cpu_high_usage.md", "CPU 告警处理", 0, null)));

        // 内容高度相似的运维经验
        String expId = service.saveCandidate(draft(
                "HighCPUUsage", "payment-service", "CPU 使用率过高")).getExperience().getId();
        service.confirm(expId, null);

        // 存储文件相互独立
        assertNotEquals(docProps.getKeywordIndexPath(), properties.getStorePath());

        // 经验检索只返回经验记录，不会把普通文档块当作已验证经验
        List<OpsExperienceService.ExperienceMatch> matches = service.search(
                "HighCPUUsage", "payment-service", "CPU 使用率过高", 5, false);
        assertFalse(matches.isEmpty());
        assertTrue(matches.stream().allMatch(m -> m.getExperience() instanceof OpsExperience));
        assertTrue(matches.stream().noneMatch(m -> "doc-chunk-1".equals(m.getExperience().getId())));

        // 文档索引检索只返回文档块，不会返回经验记录
        List<org.example.search.Bm25Index.ScoredHit<KeywordChunk>> docHits =
                docIndex.search("HighCPUUsage payment-service", 5);
        assertFalse(docHits.isEmpty());
        assertTrue(docHits.stream().allMatch(h -> h.getPayload() instanceof KeywordChunk));
        assertTrue(docHits.stream().noneMatch(h -> expId.equals(h.getId())));
    }
}
