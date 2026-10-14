package org.example.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * RAG 混合检索配置
 * 对应 application.yml 中 rag.hybrid.* 配置项
 */
@Configuration
@ConfigurationProperties(prefix = "rag.hybrid")
public class HybridSearchProperties {

    /** 是否启用混合检索（关闭后退回纯向量检索） */
    private boolean enabled = true;

    /** 向量检索候选数（融合前） */
    private int vectorCandidates = 10;

    /** 关键词检索候选数（融合前） */
    private int keywordCandidates = 10;

    /** RRF 平滑参数，常用 60 */
    private double rrfK = 60.0;

    /** 关键词索引持久化文件路径（JSON），重启后从此文件恢复 */
    private String keywordIndexPath = "./data/keyword-index.json";

    /** 启动时若本地索引文件缺失，是否允许从 Milvus biz 集合全量查询重建（非破坏性迁移） */
    private boolean recoverFromMilvus = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getVectorCandidates() {
        return vectorCandidates;
    }

    public void setVectorCandidates(int vectorCandidates) {
        this.vectorCandidates = vectorCandidates;
    }

    public int getKeywordCandidates() {
        return keywordCandidates;
    }

    public void setKeywordCandidates(int keywordCandidates) {
        this.keywordCandidates = keywordCandidates;
    }

    public double getRrfK() {
        return rrfK;
    }

    public void setRrfK(double rrfK) {
        this.rrfK = rrfK;
    }

    public String getKeywordIndexPath() {
        return keywordIndexPath;
    }

    public void setKeywordIndexPath(String keywordIndexPath) {
        this.keywordIndexPath = keywordIndexPath;
    }

    public boolean isRecoverFromMilvus() {
        return recoverFromMilvus;
    }

    public void setRecoverFromMilvus(boolean recoverFromMilvus) {
        this.recoverFromMilvus = recoverFromMilvus;
    }
}
