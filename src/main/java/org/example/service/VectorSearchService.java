package org.example.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.SearchResults;
import io.milvus.param.R;
import io.milvus.param.dml.SearchParam;
import io.milvus.response.SearchResultsWrapper;
import lombok.Getter;
import lombok.Setter;
import org.example.config.HybridSearchProperties;
import org.example.constant.MilvusConstants;
import org.example.dto.KeywordChunk;
import org.example.search.Bm25Index;
import org.example.search.RrfFusion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量搜索服务
 * 负责从 Milvus 中搜索相似向量；在混合检索开启时叠加本地 BM25 关键词检索，
 * 使用 RRF 按排名融合两路候选（L2 距离与 BM25 分数量纲不同，不能直接相加）。
 * 对外方法签名与返回类型保持兼容，InternalDocsTools / RagService 无需改动。
 */
@Service
public class VectorSearchService {

    private static final Logger logger = LoggerFactory.getLogger(VectorSearchService.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MilvusServiceClient milvusClient;

    @Autowired
    private VectorEmbeddingService embeddingService;

    @Autowired
    private KeywordIndexService keywordIndexService;

    @Autowired
    private HybridSearchProperties hybridProperties;

    /**
     * 搜索相似文档（混合检索开启时为 向量 + 关键词 RRF 融合结果）
     *
     * @param query 查询文本
     * @param topK 返回最相似的K个结果
     * @return 搜索结果列表
     */
    public List<SearchResult> searchSimilarDocuments(String query, int topK) {
        if (hybridProperties != null && hybridProperties.isEnabled()) {
            return searchHybrid(query, topK);
        }
        return searchVectorOnly(query, topK);
    }

    /**
     * 纯向量检索（原有 L2 Top K 逻辑）
     *
     * @param query 查询文本
     * @param topK 返回最相似的K个结果
     * @return 搜索结果列表
     */
    public List<SearchResult> searchVectorOnly(String query, int topK) {
        try {
            logger.info("开始搜索相似文档, 查询: {}, topK: {}", query, topK);

            // 1. 将查询文本向量化
            List<Float> queryVector = embeddingService.generateQueryVector(query);
            logger.debug("查询向量生成成功, 维度: {}", queryVector.size());

            // 2. 构建搜索参数
            SearchParam searchParam = SearchParam.newBuilder()
                    .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                    .withVectorFieldName("vector")
                    .withVectors(Collections.singletonList(queryVector))
                    .withTopK(topK)
                    .withMetricType(io.milvus.param.MetricType.L2)
                    .withOutFields(List.of("id", "content", "metadata"))
                    .withParams("{\"nprobe\":10}")
                    .build();

            // 3. 执行搜索
            R<SearchResults> searchResponse = milvusClient.search(searchParam);

            if (searchResponse.getStatus() != 0) {
                throw new RuntimeException("向量搜索失败: " + searchResponse.getMessage());
            }

            // 4. 解析搜索结果
            SearchResultsWrapper wrapper = new SearchResultsWrapper(searchResponse.getData().getResults());
            List<SearchResult> results = new ArrayList<>();

            for (int i = 0; i < wrapper.getRowRecords(0).size(); i++) {
                SearchResult result = new SearchResult();
                result.setId((String) wrapper.getIDScore(0).get(i).get("id"));
                result.setContent((String) wrapper.getFieldData("content", 0).get(i));
                result.setScore(wrapper.getIDScore(0).get(i).getScore());
                
                // 解析 metadata
                Object metadataObj = wrapper.getFieldData("metadata", 0).get(i);
                if (metadataObj != null) {
                    result.setMetadata(metadataObj.toString());
                }
                result.setMatchedBy("vector");
                enrichFromMetadata(result);
                
                results.add(result);
            }

            logger.info("搜索完成, 找到 {} 个相似文档", results.size());
            return results;

        } catch (Exception e) {
            logger.error("搜索相似文档失败", e);
            throw new RuntimeException("搜索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 混合检索：向量候选 + 关键词候选，按文档块 ID 去重后 RRF 融合排序，返回 Top K。
     * 单路失败时记录并降级为另一路结果；双路都失败时抛出异常（不伪装成"没有相关文档"）。
     *
     * @param query 查询文本
     * @param topK 最终返回数量
     * @return 融合后的搜索结果列表
     */
    public List<SearchResult> searchHybrid(String query, int topK) {
        logger.info("开始混合检索, 查询: {}, topK: {}, 向量候选: {}, 关键词候选: {}, rrfK: {}",
                query, topK, hybridProperties.getVectorCandidates(),
                hybridProperties.getKeywordCandidates(), hybridProperties.getRrfK());

        // ===== 第一路：向量检索（失败时降级） =====
        List<SearchResult> vectorHits = null;
        String vectorFailure = null;
        try {
            vectorHits = searchVectorOnly(query, hybridProperties.getVectorCandidates());
        } catch (Exception e) {
            vectorFailure = e.getMessage();
            logger.warn("[降级] 向量检索路失败, 本次仅使用关键词检索结果: {}", vectorFailure);
        }

        // ===== 第二路：关键词检索（失败时降级） =====
        List<Bm25Index.ScoredHit<KeywordChunk>> keywordHits = null;
        String keywordFailure = null;
        try {
            keywordHits = keywordIndexService.search(query, hybridProperties.getKeywordCandidates());
            if (keywordIndexService.isEmpty()) {
                logger.warn("关键词索引为空（尚未建立或未恢复）, 本次关键词路无候选");
            }
        } catch (Exception e) {
            keywordFailure = e.getMessage();
            logger.warn("[降级] 关键词检索路失败, 本次仅使用向量检索结果: {}", keywordFailure);
        }

        // 双路都失败：如实抛出，由调用方区分"检索失败"与"没有相关文档"
        if (vectorHits == null && keywordHits == null) {
            throw new RuntimeException(String.format(
                    "混合检索双路均失败: 向量路[%s]; 关键词路[%s]", vectorFailure, keywordFailure));
        }

        // ===== RRF 融合（按排名融合，规避 L2 距离与 BM25 分数量纲不一致问题） =====
        List<String> vectorIds = vectorHits == null ? null
                : vectorHits.stream().map(SearchResult::getId).toList();
        List<String> keywordIds = keywordHits == null ? null
                : keywordHits.stream().map(Bm25Index.ScoredHit::getId).toList();

        Map<String, Double> fusedScores = RrfFusion.fuse(
                hybridProperties.getRrfK(), Arrays.asList(vectorIds, keywordIds));

        Map<String, Integer> vectorRankById = rankById(vectorIds);
        Map<String, Integer> keywordRankById = rankById(keywordIds);
        Map<String, SearchResult> vectorHitById = new HashMap<>();
        if (vectorHits != null) {
            for (SearchResult hit : vectorHits) {
                vectorHitById.put(hit.getId(), hit);
            }
        }
        Map<String, Bm25Index.ScoredHit<KeywordChunk>> keywordHitById = new HashMap<>();
        if (keywordHits != null) {
            for (Bm25Index.ScoredHit<KeywordChunk> hit : keywordHits) {
                keywordHitById.put(hit.getId(), hit);
            }
        }

        // ===== 按融合分数取 Top K，并按块 ID 去重组装结果 =====
        String degradationNote = buildDegradationNote(vectorFailure, keywordFailure);
        List<SearchResult> results = new ArrayList<>();
        for (Map.Entry<String, Double> entry : fusedScores.entrySet()) {
            if (results.size() >= topK) {
                break;
            }
            String id = entry.getKey();
            SearchResult vectorHit = vectorHitById.get(id);
            Bm25Index.ScoredHit<KeywordChunk> keywordHit = keywordHitById.get(id);

            SearchResult result;
            if (vectorHit != null) {
                // 向量路命中：以 Milvus 返回为基准（原文/元数据权威来源）
                result = vectorHit;
            } else if (keywordHit != null) {
                // 仅关键词路命中：从关键词索引载荷补全原文与元数据
                KeywordChunk chunk = keywordHit.getPayload();
                result = new SearchResult();
                result.setId(chunk.getId());
                result.setContent(chunk.getContent());
                result.setMetadata(chunk.getMetadata());
                result.setScore((float) keywordHit.getScore());
                result.setSourceFile(chunk.getSource());
                result.setTitle(chunk.getTitle());
                // metadata 存在时进一步补全文件名等信息（不覆盖已有值）
                enrichFromMetadata(result);
            } else {
                continue;
            }

            result.setVectorRank(vectorRankById.get(id));
            result.setKeywordRank(keywordRankById.get(id));
            result.setRrfScore(entry.getValue());
            result.setMatchedBy(vectorHit != null && keywordHit != null ? "hybrid"
                    : (vectorHit != null ? "vector" : "keyword"));
            result.setRetrievalNote(degradationNote);
            results.add(result);
        }

        logger.info("混合检索完成: 向量候选 {} 条, 关键词候选 {} 条, 融合去重后 {} 条, 返回 {} 条{}",
                vectorIds == null ? 0 : vectorIds.size(),
                keywordIds == null ? 0 : keywordIds.size(),
                fusedScores.size(), results.size(),
                degradationNote == null ? "" : "（" + degradationNote + "）");
        return results;
    }

    /**
     * 构建降级说明（两路均正常时返回 null）
     */
    private String buildDegradationNote(String vectorFailure, String keywordFailure) {
        Map<String, String> notes = new LinkedHashMap<>();
        if (vectorFailure != null) {
            notes.put("vectorPathFailed", vectorFailure);
        }
        if (keywordFailure != null) {
            notes.put("keywordPathFailed", keywordFailure);
        }
        if (notes.isEmpty()) {
            return null;
        }
        try {
            return "检索降级: " + MAPPER.writeValueAsString(notes);
        } catch (Exception e) {
            return "检索降级: " + notes;
        }
    }

    /**
     * 将有序 ID 列表转为 id -> 排名（从 1 开始）
     */
    private Map<String, Integer> rankById(List<String> ids) {
        Map<String, Integer> ranks = new HashMap<>();
        if (ids == null) {
            return ranks;
        }
        for (int i = 0; i < ids.size(); i++) {
            ranks.putIfAbsent(ids.get(i), i + 1);
        }
        return ranks;
    }

    /**
     * 从 metadata JSON 中提取来源文件与标题（尽力而为，解析失败不影响主流程；不覆盖已有值）
     */
    private void enrichFromMetadata(SearchResult result) {
        if (result.getMetadata() == null || result.getMetadata().isEmpty()) {
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(result.getMetadata());
            if (result.getSourceFile() == null && node.hasNonNull("_source")) {
                result.setSourceFile(node.get("_source").asText());
            }
            if (result.getFileName() == null && node.hasNonNull("_file_name")) {
                result.setFileName(node.get("_file_name").asText());
            }
            if (result.getTitle() == null && node.hasNonNull("title")) {
                result.setTitle(node.get("title").asText());
            }
        } catch (Exception e) {
            logger.debug("metadata 解析失败, 跳过来源信息补全: {}", e.getMessage());
        }
    }

    /**
     * 搜索结果类
     */
    @Setter
    @Getter
    public static class SearchResult {
        /** 稳定文档块 ID */
        private String id;
        /** 块原文 */
        private String content;
        /** 原始分数：纯向量路为 L2 距离（越小越相关），混合模式为融合前该路原始分数 */
        private float score;
        /** metadata JSON 字符串 */
        private String metadata;

        // ===== 混合检索扩展字段（新增字段，不影响既有调用方） =====
        /** 来源文件路径 */
        private String sourceFile;
        /** 来源文件名 */
        private String fileName;
        /** 块标题 */
        private String title;
        /** 命中来源: vector / keyword / hybrid */
        private String matchedBy;
        /** 向量路排名（从 1 开始，未命中为 null） */
        private Integer vectorRank;
        /** 关键词路排名（从 1 开始，未命中为 null） */
        private Integer keywordRank;
        /** RRF 融合分数（混合模式下有效，越大越相关） */
        private Double rrfScore;
        /** 检索降级说明（正常时为 null） */
        private String retrievalNote;
    }
}
