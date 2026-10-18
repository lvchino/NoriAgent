package org.example.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import org.example.agent.tool.OpsExperienceTools;
import org.example.config.OpsExperienceProperties;
import org.example.diagnosis.ProgressEvent;
import org.example.dto.OpsExperience;
import org.example.intent.DiagnosisScope;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 经验复用「对照实验」评测 Harness（网关式：默认跳过，不进入常规回归）。
 *
 * <p>目的：用三个服务告警场景（payment-service / order-service / user-service，各对应一种故障类型），
 * 在「关闭经验复用（OFF，空经验库）」与「开启经验复用（ON，真实已确认经验库）」两组之间做对照，
 * 量化复用经验对端到端诊断耗时的影响，并同步观测报告篇幅、是否短路跳过知识库检索、是否走快报模式、
 * 诊断成功率与经验抽取草稿数，确保「提速不以牺牲质量为代价」。</p>
 *
 * <p>自变量切换非破坏性：仅通过 {@link OpsExperienceProperties#setStorePath} + {@link OpsExperienceService#load()}
 * 在内存中切换经验库来源（只读，绝不触发 persist），实验结束恢复真实库路径，不修改 data/ops-experience.json。</p>
 *
 * <p>观测手段：给 {@link VectorSearchService}（"开始混合检索"=查知识库）与 {@link OpsExperienceTools}
 * （"[经验召回] 命中/未命中"）挂 Logback ListAppender，确定性统计每次诊断的工具行为，不依赖推断。</p>
 *
 * <p>运行前提：需 Milvus 已启动（@SpringBootTest 会急切创建 Milvus 客户端）、设置 DASHSCOPE_API_KEY，
 * 并显式开启 {@code -Deval.experience=true}（会发起真实 qwen-plus 调用）：
 * {@code mvn -o -Dtest=ExperienceReuseEvalTest -Deval.experience=true -Deval.trials=3 test}</p>
 *
 * <p>门控置于类级 {@link EnabledIfSystemProperty}：未开启时 JUnit 在加载 Spring 上下文前就跳过整个类，
 * 因此常规 {@code mvn test} 不依赖 Milvus、不耗额度、构建常绿。</p>
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "eval.experience", matches = "true",
        disabledReason = "网关式评测：需 -Deval.experience=true 才加载上下文并发起真实 LLM 调用（依赖 Milvus 与 DASHSCOPE_API_KEY）")
class ExperienceReuseEvalTest {

    @Autowired
    private AiOpsService aiOpsService;
    @Autowired
    private ChatService chatService;
    @Autowired
    private OpsExperienceService opsExperienceService;
    @Autowired
    private OpsExperienceProperties opsExperienceProperties;

    /** 三个服务告警场景，对应三种故障类型（HighCPUUsage / HighMemoryUsage / SlowResponse） */
    private static final String[] SERVICES = {"payment-service", "order-service", "user-service"};

    // CSV 列索引
    private static final int I_ARM = 0, I_SVC = 1, I_TRIAL = 2, I_WALL = 3, I_LEN = 4,
            I_DRAFTS = 5, I_SUCCESS = 6, I_DOCS = 7, I_EXPHIT = 8, I_EXPMISS = 9, I_MODEB = 10;

    @Test
    void experienceReuseControlledExperiment() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("eval.experience"),
                "跳过：需显式开启 -Deval.experience=true（会发起真实 LLM 调用）");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(),
                "跳过：DASHSCOPE_API_KEY 未设置");

        final int trials = Integer.getInteger("eval.trials", 3);
        final String realStorePath = opsExperienceProperties.getStorePath();

        // 准备空经验库文件（OFF 组）
        Path emptyStore = Paths.get("target", "eval-empty-experience.json").toAbsolutePath().normalize();
        Files.createDirectories(emptyStore.getParent());
        Files.write(emptyStore, "[]".getBytes(StandardCharsets.UTF_8));

        // Logback appender：确定性捕获「查知识库」「经验召回」行为
        Logger vsLogger = (Logger) LoggerFactory.getLogger(VectorSearchService.class);
        Logger expLogger = (Logger) LoggerFactory.getLogger(OpsExperienceTools.class);
        ListAppender<ILoggingEvent> vsApp = new ListAppender<>();
        vsApp.start();
        vsLogger.addAppender(vsApp);
        ListAppender<ILoggingEvent> expApp = new ListAppender<>();
        expApp.start();
        expLogger.addAppender(expApp);

        List<String[]> rows = new ArrayList<>();
        try {
            for (String arm : new String[]{"OFF", "ON"}) {
                opsExperienceProperties.setStorePath(arm.equals("OFF") ? emptyStore.toString() : realStorePath);
                opsExperienceService.load();
                int confirmed = opsExperienceService.list(OpsExperience.Status.CONFIRMED).size();
                System.out.println("[eval] ===== arm=" + arm + " confirmedExperiences=" + confirmed + " =====");

                for (String svc : SERVICES) {
                    for (int t = 1; t <= trials; t++) {
                        vsApp.list.clear();
                        expApp.list.clear();

                        DiagnosisScope scope = DiagnosisScope.specificService(svc, "eval");
                        DashScopeApi api = chatService.createDashScopeApi();
                        DashScopeChatModel model = chatService.createChatModel(api, 0.3, 8000, 0.9);
                        ToolCallback[] tools = chatService.getToolCallbacks();

                        List<String> progressTools = new ArrayList<>();
                        Consumer<ProgressEvent> listener = e -> {
                            if (e.getTool() != null) {
                                progressTools.add(e.getTool());
                            }
                        };

                        long startNs = System.nanoTime();
                        DiagnosisOutcome outcome = null;
                        try {
                            outcome = aiOpsService.executeDiagnosisTask(model, tools, scope, listener, null);
                        } catch (Exception ex) {
                            System.out.println("[eval] run failed arm=" + arm + " svc=" + svc
                                    + " t=" + t + " err=" + ex.getClass().getSimpleName());
                        }
                        long wallMs = (System.nanoTime() - startNs) / 1_000_000L;

                        String report = (outcome != null && outcome.getReportText() != null) ? outcome.getReportText() : "";
                        int drafts = (outcome != null && outcome.getExperienceDrafts() != null) ? outcome.getExperienceDrafts().size() : 0;
                        boolean success = outcome != null && outcome.isSuccess();
                        long docsCalls = vsApp.list.stream().filter(e -> e.getFormattedMessage().contains("开始混合检索")).count();
                        long expHit = expApp.list.stream().filter(e -> e.getFormattedMessage().contains("[经验召回] 命中")).count();
                        long expMiss = expApp.list.stream().filter(e -> e.getFormattedMessage().contains("[经验召回] 未命中")).count();
                        boolean modeB = report.contains("已知问题快报");

                        rows.add(new String[]{arm, svc, String.valueOf(t), String.valueOf(wallMs),
                                String.valueOf(report.length()), String.valueOf(drafts), String.valueOf(success),
                                String.valueOf(docsCalls), String.valueOf(expHit), String.valueOf(expMiss),
                                String.valueOf(modeB)});
                        System.out.printf("[eval] arm=%s svc=%s t=%d wallMs=%d reportLen=%d drafts=%d success=%s docs=%d expHit=%d expMiss=%d modeB=%s%n",
                                arm, svc, t, wallMs, report.length(), drafts, success, docsCalls, expHit, expMiss, modeB);
                    }
                }
            }
        } finally {
            vsLogger.detachAppender(vsApp);
            expLogger.detachAppender(expApp);
            opsExperienceProperties.setStorePath(realStorePath);
            opsExperienceService.load();
        }

        Path csv = Paths.get("target", "experience-eval.csv").toAbsolutePath().normalize();
        StringBuilder sb = new StringBuilder();
        sb.append("arm,service,trial,wallMs,reportLen,drafts,success,docsCalls,expHit,expMiss,modeB\n");
        for (String[] r : rows) {
            sb.append(String.join(",", r)).append('\n');
        }
        Files.write(csv, sb.toString().getBytes(StandardCharsets.UTF_8));

        printSummary(rows);
        System.out.println("[eval] CSV written to " + csv);
    }

    /** 汇总：每服务每组均值 + 每组总体均值 + 复用经验的绝对/相对节省 */
    private void printSummary(List<String[]> rows) {
        // arm|svc -> [n, sumWall, sumLen, sumDocs, modeBCount, successCount]
        Map<String, double[]> byArmSvc = new LinkedHashMap<>();
        Map<String, double[]> byArm = new LinkedHashMap<>();
        for (String[] r : rows) {
            double wall = Double.parseDouble(r[I_WALL]);
            double len = Double.parseDouble(r[I_LEN]);
            double docs = Double.parseDouble(r[I_DOCS]);
            double modeB = Boolean.parseBoolean(r[I_MODEB]) ? 1 : 0;
            double succ = Boolean.parseBoolean(r[I_SUCCESS]) ? 1 : 0;
            accumulate(byArmSvc, r[I_ARM] + "|" + r[I_SVC], wall, len, docs, modeB, succ);
            accumulate(byArm, r[I_ARM], wall, len, docs, modeB, succ);
        }

        System.out.println("\n==== 每服务 · 每组 均值 ====");
        System.out.printf("%-28s %4s %10s %10s %7s %8s %8s%n", "arm|service", "n", "wallMs", "reportLen", "docs", "modeB%", "success%");
        for (Map.Entry<String, double[]> e : byArmSvc.entrySet()) {
            double[] v = e.getValue();
            System.out.printf("%-28s %4.0f %10.0f %10.0f %7.1f %7.0f%% %7.0f%%%n",
                    e.getKey(), v[0], v[1] / v[0], v[2] / v[0], v[3] / v[0], 100 * v[4] / v[0], 100 * v[5] / v[0]);
        }

        System.out.println("\n==== 每组总体均值 ====");
        double offWall = 0, onWall = 0, offLen = 0, onLen = 0;
        for (Map.Entry<String, double[]> e : byArm.entrySet()) {
            double[] v = e.getValue();
            double meanWall = v[1] / v[0];
            System.out.printf("arm=%-4s n=%.0f 平均耗时=%.0fms 平均报告长度=%.0f 平均文档检索=%.1f 快报率=%.0f%% 成功率=%.0f%%%n",
                    e.getKey(), v[0], meanWall, v[2] / v[0], v[3] / v[0], 100 * v[4] / v[0], 100 * v[5] / v[0]);
            if (e.getKey().equals("OFF")) { offWall = meanWall; offLen = v[2] / v[0]; }
            else { onWall = meanWall; onLen = v[2] / v[0]; }
        }

        if (offWall > 0 && onWall > 0) {
            System.out.println("\n==== 复用经验节省（ON 相对 OFF）====");
            System.out.printf("平均耗时: OFF=%.0fms  ON=%.0fms  绝对节省=%.0fms  相对节省=%.1f%%%n",
                    offWall, onWall, offWall - onWall, 100 * (offWall - onWall) / offWall);
            System.out.printf("报告篇幅: OFF=%.0f  ON=%.0f  缩短=%.1f%%%n",
                    offLen, onLen, offLen > 0 ? 100 * (offLen - onLen) / offLen : 0);
        }
    }

    private void accumulate(Map<String, double[]> map, String key, double wall, double len, double docs, double modeB, double succ) {
        double[] v = map.computeIfAbsent(key, k -> new double[6]);
        v[0] += 1;
        v[1] += wall;
        v[2] += len;
        v[3] += docs;
        v[4] += modeB;
        v[5] += succ;
    }
}
