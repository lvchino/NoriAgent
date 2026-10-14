package org.example.service;

import org.example.config.HybridSearchProperties;
import org.example.dto.KeywordChunk;
import org.example.search.Bm25Index;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 关键词索引服务单元测试
 * 覆盖：精确术语召回、中文关键词召回、文档更新清理、重复写入去重、持久化恢复
 */
class KeywordIndexServiceTest {

    @TempDir
    Path tempDir;

    private HybridSearchProperties properties;
    private KeywordIndexService service;

    @BeforeEach
    void setUp() {
        properties = new HybridSearchProperties();
        properties.setKeywordIndexPath(tempDir.resolve("keyword-index.json").toString());
        service = new KeywordIndexService(properties);
        service.init();

        service.upsertChunks(List.of(
                chunk("doc-1", "cpu_high_usage.md", "CPU 告警处理",
                        "payment-service 服务 CPU 使用率过高时，执行 top 命令排查高占用进程，必要时扩容。"),
                chunk("doc-2", "memory_high_usage.md", "内存告警处理",
                        "order-service 出现 OOMKilled 事件，JVM 堆内存溢出，需要分析 heap dump 并调整 Xmx。"),
                chunk("doc-3", "service_unavailable.md", "服务不可用处理",
                        "网关返回 HTTP 503 Service Unavailable 时，检查上游健康检查与熔断配置。")
        ));
    }

    @Test
    void exactTermShouldBeRecalled() {
        // 服务名精确召回（含连字符术语）
        List<Bm25Index.ScoredHit<KeywordChunk>> hits = service.search("payment-service", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-1", hits.get(0).getId());

        // 错误/事件名精确召回，且大小写不敏感
        hits = service.search("oomkilled", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-2", hits.get(0).getId());

        // 状态码等数字术语精确召回
        hits = service.search("503", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-3", hits.get(0).getId());

        // 命令名精确召回
        hits = service.search("top 命令", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-1", hits.get(0).getId());
    }

    @Test
    void chineseKeywordShouldBeRecalled() {
        List<Bm25Index.ScoredHit<KeywordChunk>> hits = service.search("内存溢出", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-2", hits.get(0).getId());

        hits = service.search("CPU 使用率过高", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-1", hits.get(0).getId());
    }

    @Test
    void staleChunksShouldBeCleanedOnDocumentUpdate() {
        // 模拟文档覆盖更新：先按来源清理旧块，再写入新块
        int removed = service.deleteBySource("cpu_high_usage.md");
        assertEquals(1, removed);
        service.upsertChunks(List.of(
                chunk("doc-1-new", "cpu_high_usage.md", "CPU 告警处理（新版）",
                        "payment-service CPU 告警新版处置流程：先查看监控面板再决定扩容。")
        ));

        // 旧版本独有术语（top 命令）不再被召回，避免陈旧结果
        List<Bm25Index.ScoredHit<KeywordChunk>> hits = service.search("top 命令", 3);
        assertTrue(hits.stream().noneMatch(h -> h.getId().equals("doc-1")));

        // 新版本可被召回
        hits = service.search("监控面板", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-1-new", hits.get(0).getId());

        assertEquals(3, service.size());
    }

    @Test
    void upsertSameIdShouldNotDuplicate() {
        service.upsertChunks(List.of(
                chunk("doc-1", "cpu_high_usage.md", "CPU 告警处理",
                        "payment-service 服务 CPU 使用率过高时，执行 top 命令排查高占用进程，必要时扩容。")
        ));
        // 同 ID 重复写入应覆盖而不是产生重复
        assertEquals(3, service.size());
    }

    @Test
    void indexShouldSurviveRestartViaPersistenceFile() {
        // 模拟应用重启：新实例从持久化文件恢复
        KeywordIndexService restarted = new KeywordIndexService(properties);
        restarted.init();

        assertEquals(service.size(), restarted.size());
        List<Bm25Index.ScoredHit<KeywordChunk>> hits = restarted.search("payment-service", 3);
        assertFalse(hits.isEmpty());
        assertEquals("doc-1", hits.get(0).getId());
        assertEquals("cpu_high_usage.md", hits.get(0).getPayload().getSource());
    }

    private KeywordChunk chunk(String id, String source, String title, String content) {
        return new KeywordChunk(id, content, source, title, 0, null);
    }
}
