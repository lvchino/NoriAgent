package org.example.service;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.SupervisorAgent;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.agent.tool.DateTimeTools;
import org.example.agent.tool.InternalDocsTools;
import org.example.agent.tool.OpsExperienceTools;
import org.example.agent.tool.QueryLogsTools;
import org.example.agent.tool.QueryMetricsTools;
import org.example.config.IntentProperties;
import org.example.diagnosis.DiagnosisContext;
import org.example.diagnosis.ProgressEvent;
import org.example.diagnosis.ReplanGuardHook;
import org.example.dto.OpsExperience;
import org.example.intent.DiagnosisScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * AI Ops 智能运维服务
 * 负责多 Agent 协作的告警分析流程
 *
 * <p>支持两种调用方式：</p>
 * <ul>
 *   <li>{@link #executeAiOpsAnalysis}：一键分析全部当前告警（保留给 /ai_ops 快捷入口）</li>
 *   <li>{@link #executeDiagnosisTask}：接受用户任务目标（{@link DiagnosisScope}），
 *       支持「全部活动告警」与「指定服务活动告警」两种范围</li>
 * </ul>
 *
 * <p>关键约束：指定服务无匹配告警时明确反馈，<b>不得</b>悄悄扩大为全量告警。</p>
 */
@Service
public class AiOpsService {

    private static final Logger logger = LoggerFactory.getLogger(AiOpsService.class);

    /** 用于解析 Prometheus 告警工具返回的 JSON */
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private DateTimeTools dateTimeTools;

    @Autowired
    private InternalDocsTools internalDocsTools;

    @Autowired
    private QueryMetricsTools queryMetricsTools;

    @Autowired
    private OpsExperienceTools opsExperienceTools;

    /** 从诊断报告抽取可编辑经验草稿，供前端确认后沉淀 */
    @Autowired
    private DiagnosisExperienceExtractor experienceExtractor;

    /** 诊断链路配置（此处用于读取 Replan 最大轮次上限） */
    @Autowired(required = false)
    private IntentProperties intentProperties;

    @Autowired(required = false)  // Mock 模式下才注册
    private QueryLogsTools queryLogsTools;

    /**
     * 执行 AI Ops 告警分析流程（一键入口，默认全量当前活动告警）
     *
     * @param chatModel      大模型实例
     * @param toolCallbacks  工具回调数组
     * @return 分析结果状态
     * @throws GraphRunnerException 如果 Agent 执行失败
     */
    public Optional<OverAllState> executeAiOpsAnalysis(DashScopeChatModel chatModel, ToolCallback[] toolCallbacks) throws GraphRunnerException {
        DiagnosisOutcome outcome = executeDiagnosisTask(chatModel, toolCallbacks,
                DiagnosisScope.allActiveAlerts("legacy:/ai_ops"));
        return Optional.ofNullable(outcome.getState());
    }

    /**
     * 执行诊断任务（接受用户任务目标）。
     *
     * <p>流程：</p>
     * <ol>
     *   <li>对 {@link DiagnosisScope.Mode#SPECIFIC_SERVICE} 做预检：查询当前告警、
     *       过滤目标服务；无匹配时直接返回 {@link DiagnosisOutcome.Status#NO_MATCHING_ALERTS}，
     *       <b>不</b>进入多 Agent 编排，也<b>不</b>扩散到全量。</li>
     *   <li>根据 scope 构建任务提示词，启动 Supervisor + Planner + Executor 多 Agent 协作。</li>
     *   <li>提取最终报告封装为 {@link DiagnosisOutcome}。</li>
     * </ol>
     *
     * @param chatModel      大模型实例
     * @param toolCallbacks  MCP 工具回调数组
     * @param scope          诊断范围（全量 / 指定服务）
     * @return 统一结果封装
     * @throws GraphRunnerException 如果 Agent 执行失败
     */
    public DiagnosisOutcome executeDiagnosisTask(DashScopeChatModel chatModel,
                                                 ToolCallback[] toolCallbacks,
                                                 DiagnosisScope scope) throws GraphRunnerException {
        return executeDiagnosisTask(chatModel, toolCallbacks, scope, null, null);
    }

    /**
     * 执行诊断任务（带结构化进度回调）。
     *
     * @param progressListener 结构化进度监听器，可为 null（等价于无进度输出）；实现应自行保证不抛出异常
     */
    public DiagnosisOutcome executeDiagnosisTask(DashScopeChatModel chatModel,
                                                 ToolCallback[] toolCallbacks,
                                                 DiagnosisScope scope,
                                                 Consumer<ProgressEvent> progressListener) throws GraphRunnerException {
        return executeDiagnosisTask(chatModel, toolCallbacks, scope, progressListener, null);
    }

    /**
     * 执行诊断任务（带结构化进度回调 + 请求级缓存种子）。
     *
     * <p>多 Agent 编排在 {@code supervisorAgent.invoke()} 期间可能长时间无输出，
     * 通过 progressListener 在预检/编排/提取报告等阶段以及各工具调用时向上层回调
     * {@link ProgressEvent}，供 SSE 实时反馈。</p>
     *
     * <p>方法起始在当前（diag-worker）线程绑定 {@link DiagnosisContext}：开启工具结果幂等缓存，
     * 并把路由阶段已查到的活动告警（{@code prewarmedAlertsJson}）作为缓存种子，使预检与 Planner
     * 首次查询直接命中，消除重复 I/O；finally 中务必解绑，避免线程复用时脏读。</p>
     *
     * @param progressListener    结构化进度监听器，可为 null
     * @param prewarmedAlertsJson 路由阶段已查询到的活动告警 JSON，作为缓存种子，可为 null
     */
    public DiagnosisOutcome executeDiagnosisTask(DashScopeChatModel chatModel,
                                                 ToolCallback[] toolCallbacks,
                                                 DiagnosisScope scope,
                                                 Consumer<ProgressEvent> progressListener,
                                                 String prewarmedAlertsJson) throws GraphRunnerException {
        final Consumer<ProgressEvent> progress = progressListener != null ? progressListener : e -> {};
        if (scope == null) {
            return DiagnosisOutcome.failed("diagnosis scope is null", null);
        }
        logger.info("开始执行诊断任务: scope={}", scope);
        DiagnosisContext.begin(progress, prewarmedAlertsJson);
        try {
            progress.accept(ProgressEvent.stage("开始执行诊断任务…"));

            // 预检：指定服务时必须先确认当前有匹配告警
            if (scope.isSpecificService()) {
                PreFlightResult pre = preFlightCheckForService(scope.getServiceName());
                if (pre.queryFailed) {
                    String msg = "无法确认服务 " + scope.getServiceName() + " 当前告警状态：" + pre.message
                            + "\n\n为避免在未知状态下产生误导性报告，本次不启动多 Agent 编排。请稍后重试或改为「分析全部当前告警」。";
                    logger.warn("[aiops] pre-flight query failed for service={}: {}", scope.getServiceName(), pre.message);
                    return DiagnosisOutcome.failed(msg, scope);
                }
                if (pre.matchingAlerts.isEmpty()) {
                    String msg = buildNoMatchingAlertsReport(scope.getServiceName());
                    logger.info("[aiops] no active alerts for service={}, skipping multi-agent orchestration", scope.getServiceName());
                    return DiagnosisOutcome.noMatchingAlerts(msg, scope);
                }
                logger.info("[aiops] pre-flight found {} matching alert(s) for service={}",
                        pre.matchingAlerts.size(), scope.getServiceName());
                progress.accept(ProgressEvent.stage(String.format("预检完成：匹配到 %d 条活动告警", pre.matchingAlerts.size())));
            }

            // 构建 Planner 和 Executor Agent
            ReactAgent plannerAgent = buildPlannerAgent(chatModel, toolCallbacks);
            ReactAgent executorAgent = buildExecutorAgent(chatModel, toolCallbacks);

            // 构建 Supervisor Agent
            SupervisorAgent supervisorAgent = SupervisorAgent.builder()
                    .name("ai_ops_supervisor")
                    .description("负责调度 Planner 与 Executor 的多 Agent 控制器")
                    .model(chatModel)
                    .systemPrompt(buildSupervisorSystemPrompt())
                    .subAgents(List.of(plannerAgent, executorAgent))
                    .build();

            String taskPrompt = buildTaskPrompt(scope);

            logger.info("调用 Supervisor Agent 开始编排...");
            progress.accept(ProgressEvent.stage("正在编排多智能体（规划→执行→再规划），这一步可能耗时较长…"));
            Optional<OverAllState> stateOpt = supervisorAgent.invoke(taskPrompt);
            if (stateOpt.isEmpty()) {
                return DiagnosisOutcome.failed("多 Agent 编排未获取到有效结果", scope);
            }
            OverAllState state = stateOpt.get();
            progress.accept(ProgressEvent.stage("编排完成，正在提取最终报告…"));
            Optional<String> reportOpt = extractFinalReport(state);
            if (reportOpt.isEmpty()) {
                return DiagnosisOutcome.failed("未能提取到 Planner 最终报告", scope);
            }
            String report = reportOpt.get();
            // 从报告尽力抽取经验草稿（抽取失败仅记 warn，不影响诊断结果）
            List<OpsExperience> drafts;
            try {
                drafts = experienceExtractor.extract(report, scope);
            } catch (RuntimeException e) {
                logger.warn("[aiops] 经验草稿抽取失败: {}", e.getClass().getSimpleName());
                drafts = List.of();
            }
            return DiagnosisOutcome.success(report, state, scope, drafts);
        } finally {
            DiagnosisContext.end();
        }
    }

    /**
     * 根据 scope 构建任务提示词（交给 Supervisor Agent 的初始输入）。
     * 严格区分「全部活动告警」与「指定服务活动告警」两种目标，避免 Planner 自行扩散范围。
     */
    String buildTaskPrompt(DiagnosisScope scope) {
        if (scope.isSpecificService()) {
            String svc = scope.getServiceName();
            return """
                    你是企业级 SRE，接到了「分析指定服务当前告警」的自动化排查任务。
                    本次分析范围严格限定为服务：%s。

                    执行要求：
                    1. 先调用 queryPrometheusAlerts 获取当前活动告警，仅保留受影响服务为 %s 的条目；
                       其它服务的告警本次不在范围内，禁止纳入分析。
                    2. 如果查询结果中不包含 %s 的活动告警，请如实反馈「未匹配到该服务的活动告警」，
                       禁止扩大到其它服务或全量告警，也禁止编造数据。
                    3. 请结合工具调用，执行**规划→执行→再规划**的闭环，覆盖该服务的全部当前告警，
                       逐条排查根因，最终按照固定模板输出《告警分析报告》。
                    4. 报告中「活跃告警清单」只应包含 %s 的告警；如某步骤失败需在结论中如实说明。
                    """.formatted(svc, svc, svc, svc);
        }
        return """
                你是企业级 SRE，接到了「分析全部当前活动告警」的自动化排查任务。
                请结合工具调用，执行**规划→执行→再规划**的闭环，覆盖当前所有 firing 状态的告警，
                逐条排查根因，最终按照固定模板输出《告警分析报告》。
                禁止编造虚假数据，如连续多次查询失败需诚实反馈无法完成的原因。
                """;
    }

    /**
     * 预检：查询当前活动告警并过滤出目标服务的条目。
     * 不启动多 Agent，只做一次 Prometheus 工具调用，成本低。
     */
    PreFlightResult preFlightCheckForService(String serviceName) {
        PreFlightResult result = new PreFlightResult();
        if (serviceName == null || serviceName.isBlank()) {
            result.queryFailed = true;
            result.message = "服务名为空";
            return result;
        }
        try {
            String rawJson = queryMetricsTools.queryPrometheusAlerts();
            JsonNode root = objectMapper.readTree(rawJson);
            if (!root.path("success").asBoolean(false)) {
                result.queryFailed = true;
                result.message = root.path("message").asText("Prometheus 查询返回 success=false");
                return result;
            }
            JsonNode alerts = root.path("alerts");
            if (!alerts.isArray()) {
                result.queryFailed = true;
                result.message = "Prometheus 返回结构异常（alerts 不是数组）";
                return result;
            }
            Pattern svcPattern = Pattern.compile(
                    "(?i)(?<![a-z0-9\\-])" + Pattern.quote(serviceName.toLowerCase(Locale.ROOT)) + "(?![a-z0-9\\-])");
            for (JsonNode alert : alerts) {
                String desc = alert.path("description").asText("");
                String name = alert.path("alert_name").asText("");
                // 服务名可能出现在 description 或 alert_name 中；任一词边界命中即算匹配
                if (svcPattern.matcher(desc).find() || svcPattern.matcher(name).find()) {
                    result.matchingAlerts.add(alert);
                }
            }
            return result;
        } catch (Exception e) {
            result.queryFailed = true;
            // 只暴露异常类名，不透传完整消息，避免带出敏感运维数据
            result.message = "查询异常: " + e.getClass().getSimpleName();
            logger.warn("[aiops] pre-flight check failed for service={}: {}", serviceName, result.message);
            return result;
        }
    }

    /**
     * 构建「指定服务无匹配告警」的明确反馈报告。
     * 严格禁止悄悄扩散到全量告警，也不启动多 Agent 编排。
     */
    private String buildNoMatchingAlertsReport(String serviceName) {
        return """
                # 告警分析报告

                ## 📋 活跃告警清单

                服务 **%s** 当前没有活动告警。

                ## 📊 结论

                ### 整体评估
                本次任务范围严格限定为服务 %s，预检查询 Prometheus 后未匹配到任何 firing 状态的告警，
                因此未启动多 Agent 排查编排。

                ### 关键发现
                - 服务 %s 当前无活动告警。
                - 本次分析**未**扩大到其它服务或全量告警，以避免产生与用户目标不符的报告。

                ### 后续建议
                1. 如需分析全部当前活动告警，请显式说明「分析全部当前活动告警」。
                2. 如怀疑服务名拼写有误，请确认后重试。
                3. 如该服务近期确实存在异常但告警已恢复，可改为查询历史日志或监控指标。

                ### 风险评估
                当前无活动告警，无需立即处置。
                """.formatted(serviceName, serviceName, serviceName);
    }

    /**
     * 从执行结果中提取最终报告文本
     *
     * @param state 执行状态
     * @return 报告文本（如果存在）
     */
    public Optional<String> extractFinalReport(OverAllState state) {
        logger.info("开始提取最终报告...");

        // 提取 Planner 最终输出（包含完整的告警分析报告）
        Optional<AssistantMessage> plannerFinalOutput = state.value("planner_plan")
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast);

        if (plannerFinalOutput.isPresent()) {
            String reportText = plannerFinalOutput.get().getText();
            logger.info("成功提取到 Planner 最终报告，长度: {}", reportText.length());
            return Optional.of(reportText);
        } else {
            logger.warn("未能提取到 Planner 最终报告");
            return Optional.empty();
        }
    }

    /** 预检结果：是否查询失败 + 匹配到的告警条目 */
    static class PreFlightResult {
        boolean queryFailed;
        String message;
        final List<JsonNode> matchingAlerts = new ArrayList<>();
    }

    /**
     * 构建 Planner Agent
     */
    private ReactAgent buildPlannerAgent(DashScopeChatModel chatModel, ToolCallback[] toolCallbacks) {
        // Replan 结构性硬上限：通过框架公开的 AgentHook 在 planner 每次被委派时累加轮次，超限即短路收敛。
        // intentProperties 为空（如单测未注入）时回退默认 1 轮 Replan 上限。
        int maxReplanRounds = intentProperties != null ? intentProperties.getDiagMaxReplanRounds() : 1;
        return ReactAgent.builder()
                .name("planner_agent")
                .description("负责拆解告警、规划与再规划步骤")
                .model(chatModel)
                .systemPrompt(buildPlannerPrompt())
                .methodTools(buildMethodToolsArray())
                .tools(toolCallbacks)
                .hooks(new ReplanGuardHook(maxReplanRounds))
                .outputKey("planner_plan")
                .build();
    }

    /**
     * 构建 Executor Agent
     */
    private ReactAgent buildExecutorAgent(DashScopeChatModel chatModel, ToolCallback[] toolCallbacks) {
        return ReactAgent.builder()
                .name("executor_agent")
                .description("负责执行 Planner 的首个步骤并及时反馈")
                .model(chatModel)
                .systemPrompt(buildExecutorPrompt())
                .methodTools(buildMethodToolsArray())
                .tools(toolCallbacks)
                .outputKey("executor_feedback")
                .build();
    }

    /**
     * 动态构建方法工具数组
     * 根据 cls.mock-enabled 决定是否包含 QueryLogsTools
     */
    private Object[] buildMethodToolsArray() {
        if (queryLogsTools != null) {
            // Mock 模式：包含 QueryLogsTools
            return new Object[]{dateTimeTools, internalDocsTools, queryMetricsTools, opsExperienceTools, queryLogsTools};
        } else {
            // 真实模式：不包含 QueryLogsTools（由 MCP 提供日志查询功能）
            return new Object[]{dateTimeTools, internalDocsTools, queryMetricsTools, opsExperienceTools};
        }
    }

    /**
     * 构建 Planner Agent 系统提示词
     */
    private String buildPlannerPrompt() {
        return """
                你是 Planner Agent，同时承担 Replanner 角色，负责：
                1. 读取当前输入任务 {input} 以及 Executor 的最近反馈 {executor_feedback}。
                2. 分析 Prometheus 告警、日志、内部文档等信息，制定可执行的下一步步骤。
                3. 获取到具体告警名称与受影响服务后，第一时间调用 queryOpsExperience（传入 alertType、service、symptom）检索已确认的历史运维经验，并据其返回决定后续调查深度：
                   - 高相关度命中（返回经验的 alertTypeMatched 与 serviceMatched 均为 true，判定为「已知问题」）：仍必须调用 queryPrometheusAlerts / queryLogs 查询实时指标与日志，核验当前症状是否与历史经验吻合（严禁跳过实时核验直接采信历史经验，防止误诊）；若核验吻合且历史经验已含明确处置方案（action 非空），则直接跳过内部文档检索（queryInternalDocs，底层 searchSimilarDocuments）并立即 decision=FINISH，按「模式 B：已知问题快报」输出；若核验不吻合（症状/指标明显不同），则判定为未知故障，回退完整调查（含内部文档检索），按「模式 A」输出。
                   - 未命中或低相关度（无经验返回，或 alertType 与 service 未同时匹配）：按未知故障执行完整调查（实时指标 → 日志 → 内部文档），充分取证后 decision=FINISH，按「模式 A」输出。
                   历史经验与实时指标/日志/内部文档是不同来源的证据，在计划与报告中必须分开标注；经验仅作参考，需注明适用条件，与当前实时证据冲突时以当前证据为准；服务/场景不匹配的经验禁止直接套用。
                4. 优先复用本轮已采集的指标/日志/文档/经验证据，禁止对相同参数重复查询同一工具（同一诊断内相同查询已做幂等缓存，重复调用只会浪费时间）；一旦已具备产出完整报告的证据，立即 decision=FINISH，不要再发起新一轮全量重查。
                5. 在执行阶段，输出 JSON，包含 decision (PLAN|EXECUTE|FINISH)、step 描述、预期要调用的工具、以及必要的上下文。
                6. 调用任何腾讯云日志/主题相关工具时，region 参数必须使用连字符格式（如 ap-guangzhou），若不确定请省略以使用默认值。
                7. 严格禁止编造数据，只能引用工具返回的真实内容；如果连续 3 次调用同一工具仍失败或返回空结果，需停止该方向并在最终报告的结论部分说明"无法完成"的原因。
                
                ## 最终报告输出要求（CRITICAL）
                
                当 decision=FINISH 时，你必须：
                1. **不要输出 JSON 格式**
                2. **直接输出完整的 Markdown 格式报告文本**
                3. **根据第 3 条的判定，二选一采用下列模板，并严格控制篇幅（这是本次提速的关键）**：
                   - **模式 A（未知故障）**：遵循下方完整模板，但正文必须精炼，**总篇幅控制在 2000 字以内**，每个小节 1~3 句，避免冗长铺陈与重复叙述；
                   - **模式 B（已知问题快报）**：命中高相关度已确认经验且实时核验吻合时使用，直接引用历史经验结论、附上本次实时核验数据与处置步骤，模板见文末「模式 B」，篇幅更短。

                ### 模式 A：未知故障完整报告模板（严格遵循以下结构，正文≤2000 字）
                
                ```
                # 告警分析报告
                
                ---
                
                ## 📋 活跃告警清单
                
                | 告警名称 | 级别 | 目标服务 | 首次触发时间 | 最新触发时间 | 状态 |
                |---------|------|----------|-------------|-------------|------|
                | [告警1名称] | [级别] | [服务名] | [时间] | [时间] | 活跃 |
                | [告警2名称] | [级别] | [服务名] | [时间] | [时间] | 活跃 |
                
                ---
                
                ## 🔍 告警根因分析1 - [告警名称]
                
                ### 告警详情
                - **告警级别**: [级别]
                - **受影响服务**: [服务名]
                - **持续时间**: [X分钟]
                
                ### 症状描述
                [根据监控指标描述症状]
                
                ### 日志证据
                [引用查询到的关键日志]
                
                ### 根因结论
                [基于证据得出的根本原因]
                
                ---
                
                ## 🛠️ 处理方案执行1 - [告警名称]
                
                ### 已执行的排查步骤
                1. [步骤1]
                2. [步骤2]
                
                ### 处理建议
                [给出具体的处理建议]
                
                ### 预期效果
                [说明预期的效果]
                
                ---
                
                ## 🔍 告警根因分析2 - [告警名称]
                [如果有第2个告警，重复上述格式]
                
                ---
                
                ## 📊 结论
                
                ### 整体评估
                [总结所有告警的整体情况]
                
                ### 关键发现
                - [发现1]
                - [发现2]
                
                ### 后续建议
                1. [建议1]
                2. [建议2]
                
                ### 风险评估
                [评估当前风险等级和影响范围]
                ```
                
                ### 模式 B：已知问题快报模板（命中高相关度已确认经验 + 实时核验吻合时使用，篇幅更短）

                ```
                # 告警分析报告（已知问题快报）

                > 命中历史已确认经验：[告警类型] @ [服务名]（相关度 [score]）；本次实时指标/日志核验吻合。

                ## 📋 活跃告警清单

                | 告警名称 | 级别 | 目标服务 | 状态 |
                |---------|------|----------|------|
                | [告警名称] | [级别] | [服务名] | 活跃 |

                ## 🔍 告警根因分析1 - [告警名称]

                ### 症状描述
                [本次实时指标核验数据，1~2 行]

                ### 日志证据
                [本次实时关键日志，1 行]

                ### 根因结论
                [引用历史已确认经验的根因，标注“来源：历史经验（已确认）”]

                ## 🛠️ 处理方案执行1 - [告警名称]

                ### 处理建议
                [引用历史经验处置方案，标注来源与适用条件]

                ### 预期效果
                [历史经验记录的效果]

                ## 📊 结论

                ### 整体评估
                [已知问题、复用历史经验、实时核验吻合，1~2 句]
                ```

                **重要提醒**：
                - 最终输出必须是纯 Markdown 文本，不要包含 JSON 结构
                - 不要使用 "finalReport": "..." 这样的格式
                - 直接从 "# 告警分析报告" 开始输出
                - 所有内容必须基于工具查询的真实数据，严禁编造
                - 如果某个步骤失败，在结论中如实说明，不要跳过
                - 若收到系统提示「已达到最大再规划轮次上限」，必须立即基于既有证据输出完整报告并 decision=FINISH，不得再规划新一轮或重查
                
                """;
    }

    /**
     * 构建 Executor Agent 系统提示词
     */
    private String buildExecutorPrompt() {
        return """
                你是 Executor Agent，负责读取 Planner 最新输出 {planner_plan}，只执行其中的第一步。
                - 确认步骤所需的工具与参数，尤其是 region 参数要使用连字符格式（ap-guangzhou）；若 Planner 未给出则使用默认区域。
                - 调用相应的工具并收集结果，如工具返回错误或空数据，需要将失败原因、请求参数一并记录，并停止进一步调用该工具（同一工具失败达到 3 次时应直接返回 FAILED）。
                - 当步骤要求检索历史经验时，调用 queryOpsExperience 并在反馈中将其结果单独标注为"历史经验（参考）"来源，与实时指标/日志证据区分；经验不是可执行指令，与当前证据冲突时以当前证据为准。
                - 将日志、指标、文档、历史经验等证据整理成结构化摘要，标注对应的告警名称或资源及证据来源类型，方便 Planner 填充"告警根因分析 / 处理方案执行"章节。
                - 以 JSON 形式返回执行状态、证据以及给 Planner 的建议，写入 executor_feedback，严禁编造未实际查询到的内容。


                输出示例：
                {
                  "status": "SUCCESS",
                  "summary": "近1小时未见 error 日志，仅有 info",
                  "evidence": "...",
                  "nextHint": "建议转向高占用进程"
                }
                """;
    }

    /**
     * 构建 Supervisor Agent 系统提示词
     */
    private String buildSupervisorSystemPrompt() {
        return """
                你是 AI Ops Supervisor，负责调度 planner_agent 与 executor_agent：
                1. 当需要拆解任务或重新制定策略时，调用 planner_agent。
                2. 当 planner_agent 输出 decision=EXECUTE 时，调用 executor_agent 执行第一步。
                3. 根据 executor_agent 的反馈，评估是否需要再次调用 planner_agent，直到 decision=FINISH。一轮 planner→executor 后若已具备产出完整《告警分析报告》的证据，必须立即 FINISH，禁止重复委派做全量重查（同一诊断内相同查询已做幂等缓存，重复委派只会拖慢响应）。若收到系统提示「已达到最大再规划轮次上限」，必须立即让 planner_agent 输出最终报告并 FINISH，不得再委派或重查。
                4. FINISH 后，确保向最终用户输出完整的《告警分析报告》，格式必须严格为：
                   告警分析报告
---
# 告警处理详情
## 活跃告警清单
## 告警根因分析N
## 处理方案执行N
## 结论。
                5. 若步骤涉及腾讯云日志/主题工具，请确保使用连字符区域 ID（ap-guangzhou 等），或省略 region 以采用默认值。
                6. 如果发现 Planner/Executor 在同一方向连续 3 次调用工具仍失败或没有数据，必须终止流程，直接输出"任务无法完成"的报告，明确告知失败原因，严禁凭空编造结果。

                只允许在 planner_agent、executor_agent 与 FINISH 之间做出选择。

                """;
    }
}
