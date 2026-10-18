package org.example.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.QueryResults;
import io.milvus.grpc.SearchResults;
import io.milvus.param.R;
import io.milvus.param.RpcStatus;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.response.QueryResultsWrapper;
import io.milvus.response.SearchResultsWrapper;
import lombok.Getter;
import lombok.Setter;
import org.example.config.HybridSearchProperties;
import org.example.constant.MilvusConstants;
import org.example.dto.KeywordChunk;
import org.example.diagnosis.DiagnosisContext;
import org.example.diagnosis.ProgressEvent;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /** 判定"仅标题/正文过薄"分片的最小正文字符数：低于此值的分片不足以独立作答 */
    private static final int THIN_CHUNK_MIN_CHARS = 40;

    /** 命中薄分片（如光杆标题块）时，向后补取的同源相邻分片数量上限 */
    private static final int THIN_EXPAND_FORWARD_WINDOW = 4;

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
        // 诊断上下文内：相同 query+topK 的检索做请求级幂等缓存，避免 Replan 重复向量化与 Milvus 检索
        DiagnosisContext ctx = DiagnosisContext.current();
        String cacheKey = null;
        if (ctx != null) {
            cacheKey = "retrieve:" + topK + "|" + (query == null ? "" : query);
            Object cached = ctx.cacheObjGet(cacheKey);
            if (cached instanceof List) {
                @SuppressWarnings("unchecked")
                List<SearchResult> hit = (List<SearchResult>) cached;
                ctx.emitTool(ProgressEvent.PHASE_RETRIEVE, "queryInternalDocs", summarize(query),
                        "命中缓存", "复用已检索的知识库内容", true);
                return hit;
            }
            ctx.emitTool(ProgressEvent.PHASE_RETRIEVE, "queryInternalDocs", summarize(query),
                    null, "正在检索内部文档知识库", false);
        }

        List<SearchResult> results = (hybridProperties != null && hybridProperties.isEnabled())
                ? searchHybrid(query, topK)
                : searchVectorOnly(query, topK);
        // 检索层兼底：命中"仅标题/正文过薄"的分片时，自动向后补取其正文分片，
        // 避免把"只有标题、没有内容"的证据直接交给模型（模型会据此拒答或凭空补写）
        List<SearchResult> expanded = expandThinResults(results);
        if (ctx != null && cacheKey != null && expanded != null) {
            ctx.cacheObjPut(cacheKey, expanded);
        }
        return expanded;
    }

    /** 截取查询摘要用于进度展示，避免超长 query 刷屏 */
    private static String summarize(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String trimmed = query.trim();
        return trimmed.length() <= 40 ? trimmed : trimmed.substring(0, 40) + "…";
    }

    /**
     * 检索层证据兼底：若召回结果中存在"仅标题/正文过薄"的分片，依据其稳定块 ID
     * 向后补取同一文档的相邻分片（即标题下的正文），使交给模型的证据尽量完整。
     * 补取到的分片追加到结果尾部并按块 ID 去重；仅做单层扩展，不对补取到的分片再递归扩展。
     */
    private List<SearchResult> expandThinResults(List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            return results;
        }

        Set<String> presentIds = new LinkedHashSet<>();
        for (SearchResult r : results) {
            if (r.getId() != null) {
                presentIds.add(r.getId());
            }
        }

        List<SearchResult> expanded = new ArrayList<>(results);
        for (SearchResult r : results) {
            if (!isThinContent(r.getContent())) {
                continue;
            }

            String source = null;
            int chunkIndex = -1;
            try {
                if (r.getMetadata() != null && !r.getMetadata().isEmpty()) {
                    JsonNode meta = MAPPER.readTree(r.getMetadata());
                    if (meta.hasNonNull("_source")) {
                        source = meta.get("_source").asText();
                    }
                    if (meta.hasNonNull("chunkIndex")) {
                        chunkIndex = meta.get("chunkIndex").asInt();
                    }
                }
            } catch (Exception e) {
                logger.debug("薄分片 metadata 解析失败, 跳过补取: {}", e.getMessage());
            }
            if (source == null || chunkIndex < 0) {
                continue;
            }

            // 依据稳定块 ID 计算其后相邻分片，按主键补取
            List<String> neighborIds = new ArrayList<>();
            for (int k = chunkIndex + 1; k <= chunkIndex + THIN_EXPAND_FORWARD_WINDOW; k++) {
                String nid = VectorIndexService.computeChunkId(source, k);
                if (presentIds.add(nid)) {
                    neighborIds.add(nid);
                }
            }
            if (neighborIds.isEmpty()) {
                continue;
            }

            List<SearchResult> neighbors = fetchChunksByIds(neighborIds);
            for (SearchResult n : neighbors) {
                n.setMatchedBy("expand");
                n.setRetrievalNote("检索层兼底: 由标题/过薄分片向后补取的正文");
                expanded.add(n);
            }
            logger.info("检索层兼底: 命中标题/过薄分片(title={}, id={}), 向后补取 {} 个正文分片",
                    r.getTitle(), r.getId(), neighbors.size());
        }
        return expanded;
    }

    /**
     * 按主键 ID 批量查询分片（用于薄分片补取）。任何失败都降级为空列表，不影响主检索流程。
     */
    private List<SearchResult> fetchChunksByIds(List<String> ids) {
        List<SearchResult> out = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            return out;
        }
        try {
            // query 需要 collection 已加载（65535 表示已加载，不是错误）
            R<RpcStatus> loadResponse = milvusClient.loadCollection(
                    LoadCollectionParam.newBuilder()
                            .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                            .build());
            if (loadResponse.getStatus() != 0 && loadResponse.getStatus() != 65535) {
                logger.warn("补取分片前加载 collection 失败: {}", loadResponse.getMessage());
                return out;
            }

            StringBuilder in = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) {
                    in.append(", ");
                }
                in.append("\"").append(ids.get(i)).append("\"");
            }

            QueryParam queryParam = QueryParam.newBuilder()
                    .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                    .withExpr("id in [" + in + "]")
                    .withOutFields(List.of("id", "content", "metadata"))
                    .withLimit((long) ids.size())
                    .build();

            R<QueryResults> response = milvusClient.query(queryParam);
            if (response.getStatus() != 0) {
                logger.warn("补取相邻分片查询失败: {}", response.getMessage());
                return out;
            }

            QueryResultsWrapper wrapper = new QueryResultsWrapper(response.getData());
            for (QueryResultsWrapper.RowRecord record : wrapper.getRowRecords()) {
                SearchResult sr = new SearchResult();
                sr.setId(String.valueOf(record.get("id")));
                Object contentObj = record.get("content");
                sr.setContent(contentObj == null ? "" : contentObj.toString());
                Object metaObj = record.get("metadata");
                if (metaObj != null) {
                    sr.setMetadata(metaObj.toString());
                }
                enrichFromMetadata(sr);
                out.add(sr);
            }
        } catch (Exception e) {
            logger.warn("补取相邻分片异常, 已降级跳过: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 判断分片内容是否"过薄"：为空、仅标题行（如 "## 排查步骤"）、或正文字符数过少。
     * 这类分片不足以独立回答问题，需要向后补取正文。
     */
    public static boolean isThinContent(String content) {
        if (content == null) {
            return true;
        }
        String trimmed = content.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        if (trimmed.startsWith("#")) {
            int nl = trimmed.indexOf('\n');
            // 只有一行标题，或标题外无正文
            if (nl < 0 || trimmed.substring(nl + 1).trim().isEmpty()) {
                return true;
            }
        }
        return trimmed.length() < THIN_CHUNK_MIN_CHARS;
    }

    /**
     * 检索结果是否包含足以回答问题的实质内容：至少存在一个非"过薄"分片。
     * 供 RagService 在补取后做证据充分性判定。
     */
    public static boolean hasSufficientEvidence(List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            return false;
        }
        for (SearchResult r : results) {
            if (!isThinContent(r.getContent())) {
                return true;
            }
        }
        return false;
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
            logger.debug("开始搜索相似文档, 查询: {}, topK: {}", query, topK);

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

            logger.debug("搜索完成, 找到 {} 个相似文档", results.size());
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
