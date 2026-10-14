package org.example.service;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.QueryResults;
import io.milvus.param.R;
import io.milvus.param.RpcStatus;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.response.QueryResultsWrapper;
import org.example.config.HybridSearchProperties;
import org.example.constant.MilvusConstants;
import org.example.dto.KeywordChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 关键词索引启动恢复
 * 应用启动后，如果本地关键词索引为空（首次启用混合检索或索引文件丢失），
 * 从 Milvus biz 集合全量 query 现有块并非破坏性重建关键词索引；
 * 已存在本地索引时不做任何操作。Milvus 不可用时仅记录降级日志，不阻断启动。
 */
@Component
public class KeywordIndexRecoveryRunner implements ApplicationRunner {

    private static final Logger logger = LoggerFactory.getLogger(KeywordIndexRecoveryRunner.class);

    /** 单次 query 的最大行数（当前文档规模远小于该值） */
    private static final long QUERY_LIMIT = 10000L;

    @Autowired
    private MilvusServiceClient milvusClient;

    @Autowired
    private KeywordIndexService keywordIndexService;

    @Autowired
    private HybridSearchProperties hybridProperties;

    @Override
    public void run(ApplicationArguments args) {
        if (!hybridProperties.isEnabled()) {
            logger.info("混合检索未启用, 跳过关键词索引恢复");
            return;
        }
        if (!keywordIndexService.isEmpty()) {
            logger.info("关键词索引已从本地文件恢复 ({} 个块), 无需从 Milvus 重建", keywordIndexService.size());
            return;
        }
        if (!hybridProperties.isRecoverFromMilvus()) {
            logger.info("已禁用从 Milvus 恢复关键词索引, 关键词路将为空直到文档重新索引");
            return;
        }

        try {
            List<KeywordChunk> chunks = queryAllChunksFromMilvus();
            if (chunks.isEmpty()) {
                logger.info("Milvus biz 集合中没有可恢复的块, 关键词索引保持为空");
                return;
            }
            keywordIndexService.rebuild(chunks);
            logger.info("✓ 关键词索引已从 Milvus 非破坏性重建完成, 共 {} 个块", chunks.size());
        } catch (Exception e) {
            // Milvus 不可用时不阻断应用启动：混合检索自动降级为纯向量路（届时向量路大概率同样失败并如实报错）
            logger.warn("[降级] 从 Milvus 重建关键词索引失败, 关键词路暂不可用: {}", e.getMessage());
        }
    }

    /**
     * 全量查询 biz 集合中的块（id / content / metadata）
     */
    private List<KeywordChunk> queryAllChunksFromMilvus() {
        // 确保 collection 已加载（query 需要；65535 表示已加载，不是错误）
        R<RpcStatus> loadResponse = milvusClient.loadCollection(
                LoadCollectionParam.newBuilder()
                        .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                        .build());
        if (loadResponse.getStatus() != 0 && loadResponse.getStatus() != 65535) {
            throw new RuntimeException("加载 collection 失败: " + loadResponse.getMessage());
        }

        QueryParam queryParam = QueryParam.newBuilder()
                .withCollectionName(MilvusConstants.MILVUS_COLLECTION_NAME)
                .withExpr("id != \"\"")
                .withOutFields(List.of("id", "content", "metadata"))
                .withLimit(QUERY_LIMIT)
                .build();

        R<QueryResults> response = milvusClient.query(queryParam);
        if (response.getStatus() != 0) {
            throw new RuntimeException("查询 collection 失败: " + response.getMessage());
        }

        QueryResultsWrapper wrapper = new QueryResultsWrapper(response.getData());
        List<QueryResultsWrapper.RowRecord> records = wrapper.getRowRecords();
        if (records.size() >= QUERY_LIMIT) {
            logger.warn("biz 集合行数达到查询上限 {}, 关键词索引可能不完整, 请提高上限或分批查询", QUERY_LIMIT);
        }

        Gson gson = new Gson();
        List<KeywordChunk> chunks = new ArrayList<>(records.size());
        for (QueryResultsWrapper.RowRecord record : records) {
            try {
                String id = String.valueOf(record.get("id"));
                Object contentObj = record.get("content");
                String content = contentObj == null ? "" : contentObj.toString();
                Object metadataObj = record.get("metadata");
                String metadataJson = metadataObj == null ? null : metadataObj.toString();

                String source = null;
                String title = null;
                int chunkIndex = 0;
                if (metadataJson != null && !metadataJson.isEmpty()) {
                    JsonObject meta = gson.fromJson(metadataJson, JsonObject.class);
                    if (meta.has("_source")) {
                        source = meta.get("_source").getAsString();
                    }
                    if (meta.has("title")) {
                        title = meta.get("title").getAsString();
                    }
                    if (meta.has("chunkIndex")) {
                        chunkIndex = meta.get("chunkIndex").getAsInt();
                    }
                }
                chunks.add(new KeywordChunk(id, content, source, title, chunkIndex, metadataJson));
            } catch (Exception e) {
                logger.warn("解析 Milvus 行记录失败, 已跳过该行: {}", e.getMessage());
            }
        }
        return chunks;
    }
}
