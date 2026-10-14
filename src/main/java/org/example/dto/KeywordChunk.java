package org.example.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 关键词索引中的文档块记录
 * 与 Milvus biz 集合中的向量块共享同一稳定 ID（source + chunkIndex 派生），
 * 用于混合检索中的去重与融合，以及本地 JSON 持久化。
 */
@Setter
@Getter
@NoArgsConstructor
public class KeywordChunk {

    /** 稳定文档块 ID（与 Milvus 中一致） */
    private String id;

    /** 块原文 */
    private String content;

    /** 来源文件路径（统一正斜杠格式，与 metadata._source 一致） */
    private String source;

    /** 块标题（可为空） */
    private String title;

    /** 块在文档内的序号 */
    private int chunkIndex;

    /** 与 Milvus 中一致的 metadata JSON 字符串（可为空） */
    private String metadata;

    public KeywordChunk(String id, String content, String source, String title, int chunkIndex, String metadata) {
        this.id = id;
        this.content = content;
        this.source = source;
        this.title = title;
        this.chunkIndex = chunkIndex;
        this.metadata = metadata;
    }
}
