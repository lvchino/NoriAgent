package org.example.diagnosis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DiagnosisContext} 请求级上下文行为测试。
 *
 * <p>验证硬护栏与进度透出赖以工作的三条核心契约：</p>
 * <ul>
 *   <li>同一上下文内相同 key 命中缓存（含路由种子），消除重复 I/O；</li>
 *   <li>跨上下文隔离：end() 后重新 begin() 不残留上一轮缓存；</li>
 *   <li>未 begin 时 current()/isActive() 为空，工具据此跳过缓存与进度（不污染 DOC_QA/RAG 链路）。</li>
 * </ul>
 */
class DiagnosisContextTest {

    @AfterEach
    void tearDown() {
        // 防止用例间 ThreadLocal 残留
        DiagnosisContext.end();
    }

    @Test
    void currentShouldBeNullWhenNotBegun() {
        assertNull(DiagnosisContext.current(), "未 begin 时 current() 必须为 null");
        assertFalse(DiagnosisContext.isActive(), "未 begin 时 isActive() 必须为 false");
    }

    @Test
    void sameContextShouldHitCacheForSameKey() {
        DiagnosisContext.begin(null, null);
        assertTrue(DiagnosisContext.isActive());
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);

        assertNull(ctx.cacheGet("k"), "写入前不应命中");
        ctx.cachePut("k", "v1");
        assertEquals("v1", ctx.cacheGet("k"), "同上下文相同 key 必须命中缓存");

        // 重复写入以最新值为准
        ctx.cachePut("k", "v2");
        assertEquals("v2", ctx.cacheGet("k"));
    }

    @Test
    void prewarmedAlertsSeedShouldPopulateAlertsCache() {
        String seed = "{\"success\":true,\"alerts\":[]}";
        DiagnosisContext.begin(null, seed);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        assertEquals(seed, ctx.cacheGet(DiagnosisContext.ALERTS_CACHE_KEY),
                "路由阶段透传的告警种子必须直接命中 ALERTS_CACHE_KEY");
    }

    @Test
    void emptyOrNullSeedShouldNotPopulateCache() {
        DiagnosisContext.begin(null, "");
        assertNull(DiagnosisContext.current().cacheGet(DiagnosisContext.ALERTS_CACHE_KEY),
                "空种子不应写入缓存");
        DiagnosisContext.end();

        DiagnosisContext.begin(null, null);
        assertNull(DiagnosisContext.current().cacheGet(DiagnosisContext.ALERTS_CACHE_KEY),
                "null 种子不应写入缓存");
    }

    @Test
    void objectCacheShouldReuseSameReference() {
        DiagnosisContext.begin(null, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        List<String> value = new ArrayList<>(List.of("a", "b"));
        assertNull(ctx.cacheObjGet("retrieve:3|q"));
        ctx.cacheObjPut("retrieve:3|q", value);
        assertSame(value, ctx.cacheObjGet("retrieve:3|q"), "对象缓存应按引用复用，避免重复检索");
    }

    @Test
    void cacheShouldBeIsolatedAcrossContexts() {
        DiagnosisContext.begin(null, null);
        DiagnosisContext.current().cachePut("shared", "first");
        DiagnosisContext.current().cacheObjPut("obj", "firstObj");
        DiagnosisContext.end();

        // 新一轮诊断：上一轮缓存不得残留
        assertNull(DiagnosisContext.current(), "end() 后 current() 必须回到 null");
        DiagnosisContext.begin(null, null);
        assertNull(DiagnosisContext.current().cacheGet("shared"), "跨上下文缓存必须隔离");
        assertNull(DiagnosisContext.current().cacheObjGet("obj"), "跨上下文对象缓存必须隔离");
    }

    @Test
    void emitShouldDeliverEventToProgressSink() {
        AtomicReference<ProgressEvent> ref = new AtomicReference<>();
        DiagnosisContext.begin(ref::set, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);

        ctx.emitTool(ProgressEvent.PHASE_COLLECT, "queryPrometheusAlerts", null, "命中缓存", "复用告警");
        ProgressEvent e = ref.get();
        assertNotNull(e, "进度事件必须送达 sink");
        assertEquals(ProgressEvent.PHASE_COLLECT, e.getPhase());
        assertEquals("queryPrometheusAlerts", e.getTool());
        assertEquals("命中缓存", e.getDetail());
        assertTrue(e.getElapsedMs() >= 0, "elapsedMs 必须非负");
    }

    @Test
    void emitShouldSwallowSinkExceptionsAndNullEvents() {
        // sink 抛异常不得中断诊断主流程
        DiagnosisContext.begin(e -> {
            throw new IllegalStateException("sink boom");
        }, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        ctx.emitTool(ProgressEvent.PHASE_RETRIEVE, "queryOpsExperience", "svc", null, "检索经验");
        ctx.emit(null); // null 事件应被安全忽略
    }

    @Test
    void nullProgressSinkShouldBeTolerated() {
        DiagnosisContext.begin(null, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        // 不抛异常即通过
        ctx.emitTool(ProgressEvent.PHASE_STAGE, null, null, null, "stage");
        assertTrue(ctx.elapsedMs() >= 0);
    }

    @Test
    void advanceRoundShouldIncrementAndGetRound() {
        DiagnosisContext.begin(null, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        assertEquals(0, ctx.getRound(), "初始轮次应为 0");
        assertEquals(1, ctx.advanceRound(), "首次自增应返回 1");
        assertEquals(2, ctx.advanceRound());
        assertEquals(2, ctx.getRound());
        ctx.setRound(5);
        assertEquals(5, ctx.getRound());
        assertEquals(6, ctx.advanceRound(), "setRound 后自增应基于新值");
    }

    @Test
    void emitToolShouldCarryCachedFlagAndCurrentRound() {
        AtomicReference<ProgressEvent> ref = new AtomicReference<>();
        DiagnosisContext.begin(ref::set, null);
        DiagnosisContext ctx = DiagnosisContext.current();
        assertNotNull(ctx);
        ctx.advanceRound(); // round=1

        ctx.emitTool(ProgressEvent.PHASE_COLLECT, "queryLogs", "app-logs", "命中缓存", "复用日志", true);
        ProgressEvent e = ref.get();
        assertNotNull(e);
        assertTrue(e.isCached(), "cached=true 必须透传");
        assertEquals(1, e.getRound(), "事件应携带当前轮次");

        ctx.emitTool(ProgressEvent.PHASE_COLLECT, "queryLogs", "app-logs", null, "查询日志");
        ProgressEvent e2 = ref.get();
        assertFalse(e2.isCached(), "旧 5 参 emitTool 默认 cached=false");
        assertEquals(1, e2.getRound());
    }

    @Test
    void progressEventToJsonShouldContainCachedAndRound() {
        ProgressEvent e = ProgressEvent.of(ProgressEvent.PHASE_COLLECT, "queryLogs", "app-logs",
                "命中缓存", "复用日志", 1200L, true, 2);
        String json = e.toJson();
        assertTrue(json.contains("\"cached\":true"), "toJson 应含 cached 字段: " + json);
        assertTrue(json.contains("\"round\":2"), "toJson 应含 round 字段: " + json);

        ProgressEvent stage = ProgressEvent.stage("进入第 1 轮规划");
        assertFalse(stage.isCached(), "stage 事件 cached 应为 false");
        assertEquals(0, stage.getRound(), "stage 事件 round 应为 0");
        assertTrue(stage.toJson().contains("\"cached\":false"));
    }
}
