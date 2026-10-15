package org.example.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 入口意图识别（Jev）配置
 * 对应 application.yml 中 intent.classifier.* 配置项
 *
 * <p>当前仅支持影子模式：分类结果只用于旁路记录，不会改变聊天执行链路。
 * 未接入正式三路分流前，请勿依赖此结果做业务判断。</p>
 */
@Configuration
@ConfigurationProperties(prefix = "intent.classifier")
public class IntentProperties {

    /** 是否启用意图识别（关闭后完全跳过 Jev 调用，零副作用） */
    private boolean enabled = false;

    /**
     * 是否运行在影子模式（仅记录分类结果、不改变执行链路）。
     * 当前实现只支持 true；未来接入三路分流后允许关闭。
     */
    private boolean shadowMode = true;

    /** Jev API 基础地址，默认 TypeSafe 官方 */
    private String baseUrl = "https://api.typesafe.ai";

    /** Jev systemone 端点路径 */
    private String endpoint = "/v1/systemone";

    /** Jev 模型名，官方推荐 jev-latest */
    private String model = "jev-latest";

    /**
     * TypeSafe API Key。
     * 只允许从环境变量或安全配置注入（application.yml 中用 ${TYPESAFE_API_KEY:} 占位），
     * 不得硬编码到源码，也不得输出到日志。
     */
    private String apiKey = "";

    /** 单次 Jev 调用超时（毫秒），影子模式下超时会直接兜底为失败结果 */
    private long timeoutMs = 3000;

    /**
     * 低置信度阈值：Jev 返回的 confidence 低于该值时，本次分类被标记为 lowConfidence=true，
     * 仅用于评估，不切换执行链路。阈值未经大规模评测，不应作为可靠标准对外宣称。
     */
    private double lowConfidenceThreshold = 0.5;

    /** 影子分类时携带的历史对话轮数（成对计算，1 表示最近 1 轮 user+assistant） */
    private int historyTurns = 2;

    /** 单条历史消息内容截断长度，防止把完整聊天内容发给分类接口 */
    private int historySnippetChars = 200;

    /** 当前问题内容截断长度，防止把过长的用户输入原样送入分类接口 */
    private int questionSnippetChars = 500;

    /** 影子分类异步线程池大小（守护线程，不阻塞聊天主流程） */
    private int asyncPoolSize = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isShadowMode() {
        return shadowMode;
    }

    public void setShadowMode(boolean shadowMode) {
        this.shadowMode = shadowMode;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public double getLowConfidenceThreshold() {
        return lowConfidenceThreshold;
    }

    public void setLowConfidenceThreshold(double lowConfidenceThreshold) {
        this.lowConfidenceThreshold = lowConfidenceThreshold;
    }

    public int getHistoryTurns() {
        return historyTurns;
    }

    public void setHistoryTurns(int historyTurns) {
        this.historyTurns = historyTurns;
    }

    public int getHistorySnippetChars() {
        return historySnippetChars;
    }

    public void setHistorySnippetChars(int historySnippetChars) {
        this.historySnippetChars = historySnippetChars;
    }

    public int getQuestionSnippetChars() {
        return questionSnippetChars;
    }

    public void setQuestionSnippetChars(int questionSnippetChars) {
        this.questionSnippetChars = questionSnippetChars;
    }

    public int getAsyncPoolSize() {
        return asyncPoolSize;
    }

    public void setAsyncPoolSize(int asyncPoolSize) {
        this.asyncPoolSize = asyncPoolSize;
    }
}
