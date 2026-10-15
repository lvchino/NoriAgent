package org.example.intent;

import org.example.config.IntentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 入口意图识别服务。
 *
 * <p>基于 Jev 的 Choice 原语，把「本轮问题 + 少量会话上下文」分类为固定的 4 类：</p>
 * <ul>
 *   <li>{@link IntentType#DOC_QA}：运维文档中已有知识/定义/流程</li>
 *   <li>{@link IntentType#LIVE_QA}：需要查询当前状态，或围绕明确对象回答一个具体运维问题</li>
 *   <li>{@link IntentType#DIAG_TASK}：完整排查任务，覆盖多目标或要求系统性根因/影响/建议/报告</li>
 *   <li>{@link IntentType#CLARIFY}：缺少必要对象或目标，无法可靠判断</li>
 * </ul>
 *
 * <p>关键约束：</p>
 * <ul>
 *   <li>模型返回的任意字符串必须先经过 {@link IntentType#fromChoice(String)} 归一化，
 *       非法值一律映射为 {@link IntentType#UNKNOWN} 并标记 failed；</li>
 *   <li>本方法本身不会抛异常：所有网络/协议/解析异常都在此处兜底为 failed 结果，
 *       保证影子模式不会让聊天失败；</li>
 *   <li>不修改任何执行链路，返回结果仅供旁路记录与评估。</li>
 * </ul>
 */
@Service
public class IntentClassifier {

    private static final Logger logger = LoggerFactory.getLogger(IntentClassifier.class);

    /** Jev questions 字典中固定的问题 ID */
    static final String QUESTION_ID = "intent";

    /** 4 类固定 criteria；顺序会影响 Jev 返回的 probabilities 字段顺序，但不影响语义 */
    static final Map<String, String> CRITERIA;

    /** Choice 判定说明。避免使用「原因」等单一关键词做绝对规则，强调最终问题意图 */
    static final String INSTRUCTIONS = """
            判断这轮用户输入的入口意图，只能从给定的 4 个选项中选一个。
            判定要点：
            1. DOC_QA：询问运维文档/知识库中已有的定义、术语、流程或标准处置手册。
               典型信号：出现「文档里」「手册」「是什么意思」「标准流程」「排查手册怎么写」等，
               且用户想要的是一段可复用的知识说明，而不是当前系统的实时状态。
            2. LIVE_QA：需要查询当前状态，或围绕一个明确对象回答一个具体运维问题。
               典型信号：「现在」「当前」「有哪些活动告警」「查一下 xxx 服务的 yyy」，
               问题范围明确、单点、可以用一次或几次工具调用直接回答。
            3. DIAG_TASK：用户交办一个完整的排查任务，覆盖多个排查目标，
               或明确要求输出系统性的根因、影响范围、处理建议与报告。
               典型信号：「分析所有活动告警」「逐条排查并生成报告」「完整根因分析」等。
               注意：仅出现「原因」二字不等于 DIAG_TASK；告警数量多也不等于 DIAG_TASK；
               需综合判断用户是否要求覆盖多目标与产出完整报告。
            4. CLARIFY：缺少必要对象或目标，无法可靠判断。
               典型信号：「帮我处理一下那个问题」「看看是不是有异常」等指代不清、缺少对象的表述。

            同时涉及文档与当前状态时，以用户「最终想回答的问题」为准，不要仅靠关键词匹配。
            存在多轮上下文时，本轮问题可能是对上一轮的追问，需结合历史判断。
            """;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("DOC_QA", "询问运维文档中已有的知识、定义、术语或标准处置流程；用户想要的是一段可复用的说明，而不是实时状态。");
        m.put("LIVE_QA", "需要查询当前状态，或围绕一个明确对象回答一个具体的运维问题；范围单点、可用少量工具调用直接回答。");
        m.put("DIAG_TASK", "用户交办一个完整排查任务，覆盖多个排查目标，或明确要求系统性输出根因、影响范围、处理建议与报告。");
        m.put("CLARIFY", "缺少必要对象或目标，指代不清，无法可靠判断到底要问文档、查实时状态还是执行排查任务。");
        CRITERIA = java.util.Collections.unmodifiableMap(m);
    }

    private final JevClient jevClient;
    private final IntentProperties properties;

    @Autowired
    public IntentClassifier(JevClient jevClient, IntentProperties properties) {
        this.jevClient = jevClient;
        this.properties = properties;
    }

    /**
     * 对本轮问题进行意图分类。
     *
     * @param question       本轮用户问题（必填，为空则直接归类为 UNKNOWN + failed，不发起 HTTP 调用）
     * @param historyForJev  仅用于分类的少量历史消息（可为空），元素为 {"role","content"}
     * @return 分类结果，永不为 null，永不抛异常
     */
    public IntentClassification classify(String question, List<Map<String, String>> historyForJev) {
        long startNs = System.nanoTime();

        if (question == null || question.trim().isEmpty()) {
            return failed(startNs, "empty question", null, null);
        }
        if (properties == null || !properties.isEnabled()) {
            // 未启用时也返回结构化失败，避免调用方需要额外 null 判断
            return failed(startNs, "classifier disabled", null, null);
        }

        JevRequest request;
        try {
            request = buildRequest(question, historyForJev);
        } catch (Exception e) {
            logger.warn("[intent] build jev request failed: {}", e.getClass().getSimpleName());
            return failed(startNs, "build request failed", null, null);
        }

        JevResponse response;
        try {
            response = jevClient.systemOne(request);
        } catch (JevClient.JevClientException e) {
            String reason = e.getMessage() == null ? "jev client error" : e.getMessage();
            // 只记录原因短语，不打印堆栈中可能带的 URL/请求头信息
            logger.warn("[intent] jev call failed: {}", reason);
            return failed(startNs, reason, null, null);
        } catch (RuntimeException e) {
            logger.warn("[intent] jev call unexpected error: {}", e.getClass().getSimpleName());
            return failed(startNs, "jev unexpected error: " + e.getClass().getSimpleName(), null, null);
        }

        return parseResponse(response, startNs);
    }

    // ==================== 内部实现 ====================

    JevRequest buildRequest(String question, List<Map<String, String>> history) {
        JevRequest.State state = new JevRequest.State();
        state.setCurrentQuestion(truncate(question, properties.getQuestionSnippetChars()));

        List<JevRequest.HistoryTurn> turns = new ArrayList<>();
        if (history != null && !history.isEmpty() && properties.getHistoryTurns() > 0) {
            int maxMessages = properties.getHistoryTurns() * 2;
            int from = Math.max(0, history.size() - maxMessages);
            for (int i = from; i < history.size(); i++) {
                Map<String, String> msg = history.get(i);
                if (msg == null) {
                    continue;
                }
                String role = msg.get("role");
                String content = msg.get("content");
                if (role == null || content == null) {
                    continue;
                }
                turns.add(new JevRequest.HistoryTurn(role, truncate(content, properties.getHistorySnippetChars())));
            }
        }
        if (!turns.isEmpty()) {
            state.setRecentHistory(turns);
        }

        JevRequest.Question q = new JevRequest.Question(INSTRUCTIONS, CRITERIA);
        Map<String, JevRequest.Question> questions = new LinkedHashMap<>();
        questions.put(QUESTION_ID, q);

        JevRequest req = new JevRequest();
        req.setModel(properties.getModel());
        req.setState(state);
        req.setQuestions(questions);
        return req;
    }

    private IntentClassification parseResponse(JevResponse response, long startNs) {
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

        if (response == null || response.getAnswers() == null) {
            return IntentClassification.builder()
                    .intent(IntentType.UNKNOWN)
                    .failed(true)
                    .failureReason("empty jev response")
                    .latencyMs(latencyMs)
                    .build();
        }
        JevResponse.Answer answer = response.getAnswers().get(QUESTION_ID);
        if (answer == null) {
            return IntentClassification.builder()
                    .intent(IntentType.UNKNOWN)
                    .failed(true)
                    .failureReason("answer not found for question id: " + QUESTION_ID)
                    .latencyMs(latencyMs)
                    .model(response.getModel())
                    .build();
        }

        String rawChoice = answer.getChoice();
        IntentType normalized = IntentType.fromChoice(rawChoice);
        double confidence = answer.getConfidence() == null ? 0.0 : answer.getConfidence();
        Map<String, Double> probs = answer.getProbabilities() == null
                ? Map.of()
                : new LinkedHashMap<>(answer.getProbabilities());

        if (normalized == IntentType.UNKNOWN) {
            // 模型返回了白名单外的字符串：视为失败，绝不让原始字符串进入业务流程
            return IntentClassification.builder()
                    .intent(IntentType.UNKNOWN)
                    .rawChoice(rawChoice)
                    .confidence(confidence)
                    .probabilities(probs)
                    .failed(true)
                    .failureReason("illegal choice from jev")
                    .latencyMs(latencyMs)
                    .model(response.getModel())
                    .build();
        }

        boolean lowConfidence = confidence < properties.getLowConfidenceThreshold();
        return IntentClassification.builder()
                .intent(normalized)
                .rawChoice(rawChoice)
                .confidence(confidence)
                .probabilities(probs)
                .lowConfidence(lowConfidence)
                .failed(false)
                .latencyMs(latencyMs)
                .model(response.getModel())
                .build();
    }

    private IntentClassification failed(long startNs, String reason, String rawChoice, String model) {
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        return IntentClassification.builder()
                .intent(IntentType.UNKNOWN)
                .rawChoice(rawChoice)
                .confidence(0.0)
                .failed(true)
                .failureReason(reason)
                .latencyMs(latencyMs)
                .model(model)
                .build();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        if (max <= 0 || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }
}
