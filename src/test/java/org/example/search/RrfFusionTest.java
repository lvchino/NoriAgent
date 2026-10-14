package org.example.search;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RRF 融合单元测试
 */
class RrfFusionTest {

    @Test
    void fuseShouldRankByReciprocalRankAndDeduplicateById() {
        List<String> vectorRanking = Arrays.asList("A", "B", "C");
        List<String> keywordRanking = Arrays.asList("B", "C", "D");

        Map<String, Double> fused = RrfFusion.fuse(60, Arrays.asList(vectorRanking, keywordRanking));

        // 按块 ID 去重：4 个唯一 ID
        assertEquals(4, fused.size());

        // B 与 C 同时被两路命中，排名应高于只被单路命中的 A 与 D
        List<String> order = new ArrayList<>(fused.keySet());
        assertEquals("B", order.get(0), "两路都靠前且排名更高的 B 应排第一");
        assertEquals("C", order.get(1));
        assertEquals("A", order.get(2));
        assertEquals("D", order.get(3));

        // RRF 分数 = Σ 1/(k + rank)，rank 从 1 开始
        assertEquals(1.0 / 63 + 1.0 / 62, fused.get("C"), 1e-9);
        assertEquals(1.0 / 61, fused.get("A"), 1e-9);
    }

    @Test
    void fuseShouldTolerateNullPathWhenOnePathFailed() {
        List<String> keywordRanking = Arrays.asList("X", "Y");

        // 向量路失败（null）：结果只来自关键词路，且保持原有顺序
        Map<String, Double> fused = RrfFusion.fuse(60, Arrays.asList(null, keywordRanking));

        assertEquals(2, fused.size());
        List<String> order = new ArrayList<>(fused.keySet());
        assertEquals(Arrays.asList("X", "Y"), order);
        assertTrue(fused.get("X") > fused.get("Y"));
    }

    @Test
    void fuseShouldWorkWithIncomparableScoreScales() {
        // L2 距离（越小越好）与 BM25 分数（越大越好）无法直接相加，
        // RRF 只使用排名：只要两路各自排序正确，融合结果就与原始分数量纲无关
        List<String> l2Ranked = Arrays.asList("doc1", "doc2");     // doc1 的 L2 距离最小
        List<String> bm25Ranked = Arrays.asList("doc2", "doc1");   // doc2 的 BM25 分数最高

        Map<String, Double> fused = RrfFusion.fuse(60, Arrays.asList(l2Ranked, bm25Ranked));

        assertEquals(2, fused.size());
        // 两路各得第一：分数相同（对称），不产生某一路量纲压制另一路的问题
        assertEquals(fused.get("doc1"), fused.get("doc2"), 1e-9);
    }

    @Test
    void fuseShouldIgnoreNullIds() {
        Map<String, Double> fused = RrfFusion.fuse(60, Arrays.asList(Arrays.asList("A", null)));
        assertEquals(1, fused.size());
        assertFalse(fused.containsKey(null));
    }
}
