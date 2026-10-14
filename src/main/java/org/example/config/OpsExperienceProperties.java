package org.example.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 运维经验记忆配置
 * 对应 application.yml 中 ops.experience.* 配置项
 */
@Configuration
@ConfigurationProperties(prefix = "ops.experience")
public class OpsExperienceProperties {

    /** 经验持久化文件路径（JSON），独立于文档知识库，重启可恢复 */
    private String storePath = "./data/ops-experience.json";

    /** 经验检索默认返回数 */
    private int searchTopK = 3;

    /** 相似案例去重阈值（症状词元 Jaccard 相似度，0~1） */
    private double duplicateSimilarityThreshold = 0.8;

    /** 入库前是否对密码/密钥/Token 等敏感信息脱敏 */
    private boolean sensitiveMaskEnabled = true;

    public String getStorePath() {
        return storePath;
    }

    public void setStorePath(String storePath) {
        this.storePath = storePath;
    }

    public int getSearchTopK() {
        return searchTopK;
    }

    public void setSearchTopK(int searchTopK) {
        this.searchTopK = searchTopK;
    }

    public double getDuplicateSimilarityThreshold() {
        return duplicateSimilarityThreshold;
    }

    public void setDuplicateSimilarityThreshold(double duplicateSimilarityThreshold) {
        this.duplicateSimilarityThreshold = duplicateSimilarityThreshold;
    }

    public boolean isSensitiveMaskEnabled() {
        return sensitiveMaskEnabled;
    }

    public void setSensitiveMaskEnabled(boolean sensitiveMaskEnabled) {
        this.sensitiveMaskEnabled = sensitiveMaskEnabled;
    }
}
