package org.example.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * 进程内 BM25 倒排索引（轻量关键词检索方案）
 * 泛型 payload 允许文档索引（KeywordChunk）与运维经验索引（OpsExperience）复用同一实现，
 * 但各自持有独立实例，保证数据边界。
 *
 * @param <T> 关联的载荷类型
 */
public class Bm25Index<T> {

    /** BM25 词频饱和参数 */
    private final double k1;
    /** BM25 文档长度归一化参数 */
    private final double b;

    private final Map<String, DocEntry<T>> docs = new ConcurrentHashMap<>();
    /** term -> 包含该 term 的文档数（df） */
    private final Map<String, Integer> documentFrequency = new ConcurrentHashMap<>();
    /** 所有文档的词元总数，用于计算平均长度 */
    private long totalTokenCount = 0;

    public Bm25Index() {
        this(1.5, 0.75);
    }

    public Bm25Index(double k1, double b) {
        this.k1 = k1;
        this.b = b;
    }

    /**
     * 新增或更新文档（同一 id 覆盖旧版本，避免重复与陈旧结果）
     */
    public synchronized void upsert(String id, String text, T payload) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("文档 id 不能为空");
        }
        removeInternal(id);

        List<String> tokens = TextTokenizer.tokenize(text);
        Map<String, Integer> freq = new HashMap<>();
        for (String token : tokens) {
            freq.merge(token, 1, Integer::sum);
        }

        DocEntry<T> entry = new DocEntry<>(freq, tokens.size(), payload);
        docs.put(id, entry);
        for (String term : freq.keySet()) {
            documentFrequency.merge(term, 1, Integer::sum);
        }
        totalTokenCount += tokens.size();
    }

    /**
     * 删除文档
     *
     * @return 是否实际删除了文档
     */
    public synchronized boolean delete(String id) {
        return removeInternal(id);
    }

    /**
     * 按条件批量删除（例如按来源文件清理旧版本块）
     *
     * @return 删除的文档数
     */
    public synchronized int deleteWhere(BiPredicate<String, T> predicate) {
        List<String> toDelete = new ArrayList<>();
        for (Map.Entry<String, DocEntry<T>> entry : docs.entrySet()) {
            if (predicate.test(entry.getKey(), entry.getValue().payload)) {
                toDelete.add(entry.getKey());
            }
        }
        for (String id : toDelete) {
            removeInternal(id);
        }
        return toDelete.size();
    }

    /**
     * 检索 Top N
     *
     * @return 按 BM25 分数降序的命中列表（分数 <= 0 的不返回）
     */
    public List<ScoredHit<T>> search(String query, int topN) {
        Map<String, Double> scores = scoresFor(query);
        List<ScoredHit<T>> hits = new ArrayList<>();
        for (Map.Entry<String, Double> entry : scores.entrySet()) {
            DocEntry<T> doc = docs.get(entry.getKey());
            if (doc != null && entry.getValue() > 0) {
                hits.add(new ScoredHit<>(entry.getKey(), entry.getValue(), doc.payload));
            }
        }
        hits.sort(Comparator.comparingDouble(ScoredHit<T>::getScore).reversed()
                .thenComparing(ScoredHit::getId));
        return hits.size() > topN ? new ArrayList<>(hits.subList(0, topN)) : hits;
    }

    /**
     * 计算查询对所有命中文档的 BM25 分数（供调用方叠加结构化过滤/加权）
     *
     * @return docId -> 分数（仅包含分数 > 0 的文档）
     */
    public Map<String, Double> scoresFor(String query) {
        Map<String, Double> scores = new HashMap<>();
        List<String> queryTokens = TextTokenizer.tokenize(query);
        if (queryTokens.isEmpty() || docs.isEmpty()) {
            return scores;
        }

        int n = docs.size();
        double avgdl = totalTokenCount == 0 ? 1.0 : (double) totalTokenCount / n;

        Map<String, Integer> countedTerms = new HashMap<>();
        for (String token : queryTokens) {
            countedTerms.merge(token, 1, Integer::sum);
        }

        for (Map.Entry<String, Integer> termEntry : countedTerms.entrySet()) {
            String term = termEntry.getKey();
            int df = documentFrequency.getOrDefault(term, 0);
            if (df == 0) {
                continue;
            }
            // BM25 IDF：ln(1 + (N - df + 0.5) / (df + 0.5))
            double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
            for (Map.Entry<String, DocEntry<T>> docEntry : docs.entrySet()) {
                int tf = docEntry.getValue().freq.getOrDefault(term, 0);
                if (tf == 0) {
                    continue;
                }
                int dl = docEntry.getValue().length;
                double tfPart = (tf * (k1 + 1)) / (tf + k1 * (1 - b + b * dl / avgdl));
                // 查询词元重复出现时按次数线性叠加
                scores.merge(docEntry.getKey(), idf * tfPart * termEntry.getValue(), Double::sum);
            }
        }
        return scores;
    }

    public int size() {
        return docs.size();
    }

    /**
     * 按 ID 获取载荷
     */
    public T getPayload(String id) {
        DocEntry<T> entry = docs.get(id);
        return entry == null ? null : entry.payload;
    }

    /**
     * 快照所有载荷（持久化导出用）
     */
    public List<T> payloads() {
        List<T> payloads = new ArrayList<>(docs.size());
        for (DocEntry<T> entry : docs.values()) {
            payloads.add(entry.payload);
        }
        return payloads;
    }

    public boolean isEmpty() {
        return docs.isEmpty();
    }

    public synchronized void clear() {
        docs.clear();
        documentFrequency.clear();
        totalTokenCount = 0;
    }

    private boolean removeInternal(String id) {
        DocEntry<T> removed = docs.remove(id);
        if (removed == null) {
            return false;
        }
        for (String term : removed.freq.keySet()) {
            documentFrequency.computeIfPresent(term, (t, cnt) -> cnt <= 1 ? null : cnt - 1);
        }
        totalTokenCount -= removed.length;
        return true;
    }

    /** 索引中的单篇文档 */
    private static class DocEntry<T> {
        final Map<String, Integer> freq;
        final int length;
        final T payload;

        DocEntry(Map<String, Integer> freq, int length, T payload) {
            this.freq = freq;
            this.length = length;
            this.payload = payload;
        }
    }

    /** 检索命中结果 */
    public static class ScoredHit<T> {
        private final String id;
        private final double score;
        private final T payload;

        public ScoredHit(String id, double score, T payload) {
            this.id = id;
            this.score = score;
            this.payload = payload;
        }

        public String getId() {
            return id;
        }

        public double getScore() {
            return score;
        }

        public T getPayload() {
            return payload;
        }
    }
}
