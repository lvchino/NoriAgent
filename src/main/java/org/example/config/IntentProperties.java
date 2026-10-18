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

    // ==================== 正式路由（三路分流）配置 ====================

    /**
     * 是否启用正式路由（DOC_QA→RAG、LIVE_QA→ReAct、DIAG_TASK→诊断）。
     * 需要 enabled=true 才生效；为 false 时仅影子分类，聊天仍走原有 ReAct 链路。
     */
    private boolean routingEnabled = false;

    /**
     * 路由模式下分类的超时（毫秒）。
     * 与影子模式不同，路由需要等待分类结果才能决定链路，因此单独配置；
     * 超时/失败后按 fallbackIntent 降级。
     */
    private long routingTimeoutMs = 4000;

    /**
     * 降级目标意图：当 Jev 失败、超时、返回 UNKNOWN 或低置信度时，回退到的链路。
     * 默认 LIVE_QA（原有 ReAct），因为它能借助工具兼顾文档与实时查询，是最宽容的安全默认。
     */
    private String fallbackIntent = "LIVE_QA";

    /**
     * 低置信度时是否也走降级（true=回退到 fallbackIntent，false=仍按模型返回的 intent 路由）。
     * 默认 true：未经评测的阈值不可靠，低置信度时回退到最宽容链路更安全。
     */
    private boolean fallbackOnLowConfidence = true;

    /**
     * CLARIFY 意图的处理方式：
     * true=直接返回固定的澄清追问话术（不调用 LLM）；
     * false=回退到 fallbackIntent 链路。
     * 默认 true，避免在意图不明时消耗模型调用。
     */
    private boolean clarifyDirectReply = true;

    /** CLARIFY 直接回复的固定话术 */
    private String clarifyMessage = "我需要更多信息才能准确处理。请补充：\n"
            + "1）您想查询的是运维文档知识、当前实时状态，还是要执行一次完整告警排查？\n"
            + "2）如果是针对具体服务，请明确服务名（如 payment-service）。";

    /**
     * DIAG_TASK 诊断执行期间 SSE 心跳间隔（秒）。
     * 多 Agent 诊断在 supervisorAgent.invoke() 期间长时间无输出，
     * 定期发送 SSE 注释心跳可维持连接、并被容器/网关视为活动流，同时能及早发现断连。
     */
    private int diagHeartbeatSeconds = 15;

    /**
     * DIAG_TASK 诊断总时限（秒）。超过该时限仍未完成则中止并如实报错，
     * 避免任务无限悬挂。注意与心跳作用不同：心跳解决长时间静默，总时限解决任务悬挂。
     */
    private int diagTimeoutSeconds = 300;

    /**
     * DIAG_TASK 诊断允许的最大 Replan（再规划）轮次。
     * Supervisor 每委派一次 planner 计为一个规划轮次；允许的总轮次 = 1（初始规划）+ 本值（再规划）。
     * 超过后由 ReplanGuardHook 短路返回收敛提示迫使编排结束，配合请求级缓存与墙钟超时做三重兜底。
     */
    private int diagMaxReplanRounds = 1;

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

    public boolean isRoutingEnabled() {
        return routingEnabled;
    }

    public void setRoutingEnabled(boolean routingEnabled) {
        this.routingEnabled = routingEnabled;
    }

    public long getRoutingTimeoutMs() {
        return routingTimeoutMs;
    }

    public void setRoutingTimeoutMs(long routingTimeoutMs) {
        this.routingTimeoutMs = routingTimeoutMs;
    }

    public String getFallbackIntent() {
        return fallbackIntent;
    }

    public void setFallbackIntent(String fallbackIntent) {
        this.fallbackIntent = fallbackIntent;
    }

    public boolean isFallbackOnLowConfidence() {
        return fallbackOnLowConfidence;
    }

    public void setFallbackOnLowConfidence(boolean fallbackOnLowConfidence) {
        this.fallbackOnLowConfidence = fallbackOnLowConfidence;
    }

    public boolean isClarifyDirectReply() {
        return clarifyDirectReply;
    }

    public void setClarifyDirectReply(boolean clarifyDirectReply) {
        this.clarifyDirectReply = clarifyDirectReply;
    }

    public String getClarifyMessage() {
        return clarifyMessage;
    }

    public void setClarifyMessage(String clarifyMessage) {
        this.clarifyMessage = clarifyMessage;
    }

    public int getDiagHeartbeatSeconds() {
        return diagHeartbeatSeconds;
    }

    public void setDiagHeartbeatSeconds(int diagHeartbeatSeconds) {
        this.diagHeartbeatSeconds = diagHeartbeatSeconds;
    }

    public int getDiagTimeoutSeconds() {
        return diagTimeoutSeconds;
    }

    public void setDiagTimeoutSeconds(int diagTimeoutSeconds) {
        this.diagTimeoutSeconds = diagTimeoutSeconds;
    }

    public int getDiagMaxReplanRounds() {
        return diagMaxReplanRounds;
    }

    public void setDiagMaxReplanRounds(int diagMaxReplanRounds) {
        this.diagMaxReplanRounds = diagMaxReplanRounds;
    }
}
