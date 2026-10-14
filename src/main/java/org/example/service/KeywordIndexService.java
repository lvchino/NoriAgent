package org.example.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.example.config.HybridSearchProperties;
import org.example.dto.KeywordChunk;
import org.example.search.Bm25Index;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 关键词索引服务
 * 基于进程内 BM25 倒排索引，为混合检索提供精确术语（服务名、错误码、告警名、命令名等）召回能力。
 * 索引以 JSON 文件持久化（重启可恢复）；文件缺失时可由 KeywordIndexRecoveryRunner 从 Milvus 非破坏性重建。
 *
 * 只负责"内部文档"数据，运维经验使用独立索引（见 OpsExperienceService），两者不共享实例，保证数据边界。
 */
@Service
public class KeywordIndexService {

    private static final Logger logger = LoggerFactory.getLogger(KeywordIndexService.class);

    private final HybridSearchProperties properties;
    private final Bm25Index<KeywordChunk> index = new Bm25Index<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    public KeywordIndexService(HybridSearchProperties properties) {
        this.properties = properties;
    }

    /**
     * 应用启动时从持久化文件恢复索引
     */
    @PostConstruct
    public void init() {
        load();
    }

    /**
     * 批量新增/更新文档块（同一 ID 覆盖旧版本，避免重复或陈旧结果）
     */
    public void upsertChunks(List<KeywordChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        for (KeywordChunk chunk : chunks) {
            index.upsert(chunk.getId(), chunk.getContent(), chunk);
        }
        save();
        logger.info("关键词索引已更新 {} 个文档块, 当前索引规模: {}", chunks.size(), index.size());
    }

    /**
     * 按来源文件清理旧版本块（上传覆盖/重建索引时调用）
     *
     * @return 清理的块数量
     */
    public int deleteBySource(String source) {
        if (source == null || source.isEmpty()) {
            return 0;
        }
        int removed = index.deleteWhere((id, chunk) -> source.equals(chunk.getSource()));
        if (removed > 0) {
            save();
            logger.info("关键词索引已清理来源 {} 的 {} 个旧块", source, removed);
        }
        return removed;
    }

    /**
     * 关键词检索
     *
     * @param query 查询文本
     * @param topN  返回候选数
     * @return 按 BM25 分数降序的命中列表
     */
    public List<Bm25Index.ScoredHit<KeywordChunk>> search(String query, int topN) {
        return index.search(query, topN);
    }

    /**
     * 按 ID 获取块（融合后补全内容用）
     */
    public KeywordChunk getById(String id) {
        return index.getPayload(id);
    }

    public boolean isEmpty() {
        return index.isEmpty();
    }

    public int size() {
        return index.size();
    }

    /**
     * 全量替换索引内容（从 Milvus 重建时使用）
     */
    public void rebuild(List<KeywordChunk> chunks) {
        index.clear();
        if (chunks != null) {
            for (KeywordChunk chunk : chunks) {
                index.upsert(chunk.getId(), chunk.getContent(), chunk);
            }
        }
        save();
        logger.info("关键词索引已全量重建, 规模: {}", index.size());
    }

    /**
     * 持久化到 JSON 文件（临时文件 + 原子替换，避免半写状态）
     */
    public synchronized void save() {
        Path path = Paths.get(properties.getKeywordIndexPath()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(path.getParent());
            Path tempFile = path.resolveSibling(path.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tempFile.toFile(), index.payloads());
            Files.move(tempFile, path, StandardCopyOption.REPLACE_EXISTING);
            logger.debug("关键词索引已持久化到 {}, 共 {} 个块", path, index.size());
        } catch (IOException e) {
            // 持久化失败不影响内存索引可用性，仅记录（下次变更时会重试）
            logger.warn("关键词索引持久化失败（内存索引仍可用）: {}", e.getMessage());
        }
    }

    /**
     * 从 JSON 文件加载索引（文件不存在时保持空索引，等待恢复或重建）
     */
    public synchronized void load() {
        Path path = Paths.get(properties.getKeywordIndexPath()).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            logger.info("关键词索引文件不存在, 跳过加载: {}", path);
            return;
        }
        try {
            KeywordChunk[] chunks = objectMapper.readValue(path.toFile(), KeywordChunk[].class);
            index.clear();
            for (KeywordChunk chunk : chunks) {
                index.upsert(chunk.getId(), chunk.getContent(), chunk);
            }
            logger.info("关键词索引已从 {} 恢复, 共 {} 个块", path, chunks.length);
        } catch (IOException e) {
            logger.warn("关键词索引文件加载失败, 将等待从 Milvus 重建: {}", e.getMessage());
        }
    }

    /**
     * 快照所有块载荷
     */
    public List<KeywordChunk> snapshotPayloads() {
        return index.payloads();
    }
}
