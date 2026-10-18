package org.example.service;

import org.example.config.HybridSearchProperties;
import org.example.diagnosis.DiagnosisContext;
import org.example.dto.KeywordChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 混合检索单元测试（VectorSearchService.searchHybrid）
 * 覆盖：去重融合、单路失败降级（有记录）、双路失败如实报错、混合检索开关
 * 向量路通过 spy 打桩隔离，避免依赖真实 Milvus / DashScope
 */
class VectorSearchHybridTest {

    @TempDir
    Path tempDir;

    private HybridSearchProperties properties;
    private KeywordIndexService keywordIndexService;

    @BeforeEach
    void setUp() {
        properties = new HybridSearchProperties();
        properties.setEnabled(true);
        properties.setVectorCandidates(10);
        properties.setKeywordCandidates(10);
        properties.setRrfK(60);
        properties.setKeywordIndexPath(tempDir.resolve("keyword-index.json").toString());

        keywordIndexService = new KeywordIndexService(properties);
        keywordIndexService.init();
        keywordIndexService.upsertChunks(List.of(
                new KeywordChunk("chunk-a",
                        "payment-service 服务 CPU 使用率过高时，执行 top 命令排查高占用进程。",
                        "cpu_high_usage.md", "CPU 告警处理", 0, null),
                new KeywordChunk("chunk-b",
                        "payment-service 出现 OOMKilled 事件的处置记录。",
                        "memory_high_usage.md", "内存告警处理", 0, null)
        ));
    }

    private VectorSearchService spyService(KeywordIndexService keywordSvc) {
        VectorSearchService service = spy(new VectorSearchService());
        ReflectionTestUtils.setField(service, "keywordIndexService", keywordSvc);
        ReflectionTestUtils.setField(service, "hybridProperties", properties);
        return service;
    }

    private VectorSearchService.SearchResult vectorHit(String id, float l2Score, String content) {
        VectorSearchService.SearchResult result = new VectorSearchService.SearchResult();
        result.setId(id);
        result.setContent(content);
        result.setScore(l2Score);
        result.setMatchedBy("vector");
        return result;
    }

    @Test
    void fusionShouldDeduplicateByIdAndPreferBothPathHits() {
        VectorSearchService service = spyService(keywordIndexService);
        // 向量路：chunk-b 距离最近排第一，chunk-c 仅向量路命中；
        // 关键词路（BM25）：查询同时命中 chunk-b（含 OOMKilled）与 chunk-a（含 payment-service），chunk-c 无关键词命中
        doReturn(List.of(
                vectorHit("chunk-b", 0.10f, "向量召回的内存处理文档"),
                vectorHit("chunk-c", 0.20f, "向量召回的磁盘处理文档"),
                vectorHit("chunk-a", 0.35f, "向量召回的 CPU 处理文档")
        )).when(service).searchVectorOnly(anyString(), anyInt());

        List<VectorSearchService.SearchResult> results =
                service.searchHybrid("payment-service OOMKilled", 5);

        // 按块 ID 去重：三块各出现一次
        assertEquals(3, results.size());
        assertEquals(3, results.stream().map(VectorSearchService.SearchResult::getId).distinct().count());

        // chunk-b 两路都排第一，RRF 融合后应排第一
        VectorSearchService.SearchResult top = results.get(0);
        assertEquals("chunk-b", top.getId());
        assertEquals("hybrid", top.getMatchedBy());
        assertEquals(1, top.getVectorRank());
        assertEquals(1, top.getKeywordRank());
        assertNotNull(top.getRrfScore());
        assertNull(top.getRetrievalNote(), "两路正常时不应有降级说明");

        // chunk-a 两路都命中但排名靠后，排第二
        assertEquals("chunk-a", results.get(1).getId());
        assertEquals("hybrid", results.get(1).getMatchedBy());

        // chunk-c 仅向量路命中，matchedBy 为 vector 且无关键词排名
        VectorSearchService.SearchResult vectorOnly = results.get(2);
        assertEquals("chunk-c", vectorOnly.getId());
        assertEquals("vector", vectorOnly.getMatchedBy());
        assertNull(vectorOnly.getKeywordRank());
    }

    @Test
    void vectorPathFailureShouldDegradeToKeywordOnlyWithNote() {
        VectorSearchService service = spyService(keywordIndexService);
        doThrow(new RuntimeException("milvus unavailable")).when(service).searchVectorOnly(anyString(), anyInt());

        List<VectorSearchService.SearchResult> results =
                service.searchHybrid("top 命令", 5);

        assertFalse(results.isEmpty(), "向量路失败时应降级返回关键词路结果，而不是空结果");
        assertTrue(results.stream().allMatch(r -> "keyword".equals(r.getMatchedBy())));
        // 降级必须有记录可追溯
        String note = results.get(0).getRetrievalNote();
        assertNotNull(note);
        assertTrue(note.contains("vectorPathFailed"), "降级说明应记录向量路失败: " + note);
        // 关键词路命中的结果应携带原文与来源信息（top 命令仅 chunk-a 包含）
        assertEquals("chunk-a", results.get(0).getId());
        assertEquals("cpu_high_usage.md", results.get(0).getSourceFile());
        assertEquals("CPU 告警处理", results.get(0).getTitle());
        assertNotNull(results.get(0).getContent());
    }

    @Test
    void keywordPathFailureShouldDegradeToVectorOnlyWithNote() {
        KeywordIndexService failingKeywordService = mock(KeywordIndexService.class);
        when(failingKeywordService.search(anyString(), anyInt())).thenThrow(new RuntimeException("index corrupted"));

        VectorSearchService service = spyService(failingKeywordService);
        doReturn(List.of(vectorHit("chunk-a", 0.12f, "向量召回的 CPU 处理文档")))
                .when(service).searchVectorOnly(anyString(), anyInt());

        List<VectorSearchService.SearchResult> results =
                service.searchHybrid("payment-service", 5);

        assertEquals(1, results.size());
        assertEquals("chunk-a", results.get(0).getId());
        assertEquals("vector", results.get(0).getMatchedBy());
        String note = results.get(0).getRetrievalNote();
        assertNotNull(note);
        assertTrue(note.contains("keywordPathFailed"), "降级说明应记录关键词路失败: " + note);
    }

    @Test
    void bothPathsFailureShouldThrowInsteadOfPretendingNoDocs() {
        KeywordIndexService failingKeywordService = mock(KeywordIndexService.class);
        when(failingKeywordService.search(anyString(), anyInt())).thenThrow(new RuntimeException("index corrupted"));

        VectorSearchService service = spyService(failingKeywordService);
        doThrow(new RuntimeException("milvus unavailable")).when(service).searchVectorOnly(anyString(), anyInt());

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> service.searchHybrid("payment-service", 5));
        assertTrue(exception.getMessage().contains("双路均失败"),
                "双路失败必须如实报错，不能伪装成没有相关文档: " + exception.getMessage());
    }

    @Test
    void disabledHybridShouldFallBackToPureVectorSearch() {
        properties.setEnabled(false);
        VectorSearchService service = spyService(keywordIndexService);
        doReturn(List.of(vectorHit("chunk-a", 0.12f, "向量召回的 CPU 处理文档")))
                .when(service).searchVectorOnly(anyString(), anyInt());

        List<VectorSearchService.SearchResult> results =
                service.searchSimilarDocuments("payment-service", 3);

        assertEquals(1, results.size());
        assertEquals("vector", results.get(0).getMatchedBy());
        assertNull(results.get(0).getRrfScore());
    }

    /**
     * 诊断上下文激活时，相同 query+topK 的检索必须命中请求级幂等缓存，
     * 避免 Replan 第二轮重复向量化与 Milvus 检索；未激活时行为不变（见其它用例）。
     */
    @Test
    void activeContextShouldCacheSameQueryAndSkipSecondRetrieval() {
        properties.setEnabled(false); // 走纯向量路，隔离关键词依赖
        VectorSearchService service = spyService(keywordIndexService);
        doReturn(List.of(vectorHit("chunk-a", 0.12f, "向量召回的 CPU 处理文档")))
                .when(service).searchVectorOnly(anyString(), anyInt());

        DiagnosisContext.begin(null, null);
        try {
            List<VectorSearchService.SearchResult> first = service.searchSimilarDocuments("payment-service", 3);
            List<VectorSearchService.SearchResult> second = service.searchSimilarDocuments("payment-service", 3);
            assertEquals(1, first.size());
            assertSame(first, second, "同上下文相同 query+topK 必须命中缓存，复用同一结果引用");
            verify(service, times(1)).searchVectorOnly(anyString(), anyInt());
        } finally {
            DiagnosisContext.end();
        }
    }
}
