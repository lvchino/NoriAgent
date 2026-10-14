package org.example.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF (Reciprocal Rank Fusion) 融合工具
 * 只依赖各路检索的排名而不依赖原始分数，天然适配 L2 距离（越小越好）与
 * BM25 分数（越大越好）这类尺度/方向都不一致的多路结果融合。
 *
 * score(d) = Σ_i 1 / (rrfK + rank_i(d))，rank 从 1 开始
 */
public final class RrfFusion {

    private RrfFusion() {
        // 工具类，禁止实例化
    }

    /**
     * 融合多路排名
     *
     * @param rrfK          RRF 平滑参数（常用 60），越大越弱化头部排名的优势
     * @param rankedIdLists 多路检索结果，每路为按相关性从优到劣排序的文档 ID 列表；允许某路为 null（表示该路失败）
     * @return docId -> RRF 分数，按分数降序排列
     */
    public static Map<String, Double> fuse(double rrfK, List<List<String>> rankedIdLists) {
        Map<String, Double> scores = new LinkedHashMap<>();
        if (rankedIdLists == null) {
            return scores;
        }
        for (List<String> rankedIds : rankedIdLists) {
            if (rankedIds == null) {
                continue;
            }
            for (int rank = 0; rank < rankedIds.size(); rank++) {
                String id = rankedIds.get(rank);
                if (id == null) {
                    continue;
                }
                scores.merge(id, 1.0 / (rrfK + rank + 1), Double::sum);
            }
        }

        // 按分数降序、id 升序（保证确定性）排序
        List<Map.Entry<String, Double>> entries = new ArrayList<>(scores.entrySet());
        entries.sort(Comparator.comparingDouble(Map.Entry<String, Double>::getValue).reversed()
                .thenComparing(Map.Entry::getKey));
        Map<String, Double> sorted = new LinkedHashMap<>();
        for (Map.Entry<String, Double> entry : entries) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        return sorted;
    }
}
