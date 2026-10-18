package org.example.diagnosis;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Replan 结构性硬上限护栏（挂载在 planner ReactAgent 的 BEFORE_AGENT 位置）。
 *
 * <p>spring-ai-alibaba 的 {@code SupervisorAgent} 不暴露迭代/再规划上限 API，其终止完全由
 * {@code SupervisorEdgeAction} 的 LLM 决策驱动。本护栏<b>不使用反射、不覆盖任何框架内部类</b>，
 * 仅通过框架<b>公开</b>的 {@link AgentHook} 扩展点实现：Supervisor 每委派一次 planner，
 * 本钩子的 {@link #beforeAgent} 就执行一次，据此确定性地累加「规划轮次」。</p>
 *
 * <p>轮次状态优先维护在我们自己的 {@link DiagnosisContext}（ThreadLocal，跨 planner 多次调用持续累加，
 * 与第一阶段「工具在 diag-worker 线程可见上下文」的假设一致）；若上下文不可见（例如钩子在非预期线程执行），
 * 退化为框架的 {@code config.context()} 计数（与内置 {@code ModelCallLimitHook} 同款机制），保证上限仍生效。</p>
 *
 * <p>当轮次超过「1 轮初始规划 + maxReplanRounds 轮再规划」时，短路返回一条强收敛提示（并入共享 messages，
 * 供 Supervisor 读取后 FINISH），同时 {@code jump_to=end} 确定性终止本轮 planner 子图。此前轮次 planner
 * 已写入 {@code planner_plan}，故最终报告不会丢失。</p>
 */
@HookPositions(HookPosition.BEFORE_AGENT)
public class ReplanGuardHook extends AgentHook {

    private static final Logger logger = LoggerFactory.getLogger(ReplanGuardHook.class);

    /** 上下文不可见时的兜底轮次计数键（存放于 RunnableConfig.context()） */
    private static final String FALLBACK_ROUND_KEY = "__replan_round__";

    private final int maxReplanRounds;

    public ReplanGuardHook(int maxReplanRounds) {
        this.maxReplanRounds = Math.max(0, maxReplanRounds);
    }

    @Override
    public String getName() {
        return "ReplanGuard";
    }

    @Override
    public List<JumpTo> canJumpTo() {
        return List.of(JumpTo.end);
    }

    @Override
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        DiagnosisContext ctx = DiagnosisContext.current();
        int round = (ctx != null) ? ctx.advanceRound() : incrementFallback(config);

        if (logger.isDebugEnabled()) {
            logger.debug("[replan-guard] planner BEFORE_AGENT round={}, thread={}, ctxActive={}",
                    round, Thread.currentThread().getName(), ctx != null);
        }

        if (ctx != null) {
            ctx.emit(ProgressEvent.stage("进入第 " + round + " 轮规划"));
        }

        int allowed = 1 + maxReplanRounds;
        if (round > allowed) {
            String convergence = buildConvergenceMessage(maxReplanRounds);
            logger.info("[replan-guard] 达到最大规划轮次上限（round={} > allowed={}），短路收敛并跳转 END",
                    round, allowed);
            Map<String, Object> updates = new HashMap<>();
            updates.put("messages", List.of(new AssistantMessage(convergence)));
            updates.put("jump_to", JumpTo.end);
            return CompletableFuture.completedFuture(updates);
        }
        return CompletableFuture.completedFuture(Map.of());
    }

    /** 上下文不可见时的兜底：在 RunnableConfig.context() 内维护轮次计数 */
    private int incrementFallback(RunnableConfig config) {
        if (config == null || config.context() == null) {
            return 1;
        }
        Map<String, Object> context = config.context();
        int current = context.containsKey(FALLBACK_ROUND_KEY) ? (int) context.get(FALLBACK_ROUND_KEY) : 0;
        int next = current + 1;
        context.put(FALLBACK_ROUND_KEY, next);
        return next;
    }

    private String buildConvergenceMessage(int maxReplanRounds) {
        return String.format(
                "已达到最大再规划轮次上限（%d 轮 Replan），现有指标/日志/文档/历史经验证据已足以定论。"
                        + "请立即基于既有证据输出完整的《告警分析报告》并结束（decision=FINISH），"
                        + "禁止再发起新一轮全量重查或委派。",
                maxReplanRounds);
    }
}
