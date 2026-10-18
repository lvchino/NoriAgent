package org.example.diagnosis;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ReplanGuardHook} 单元测试。
 *
 * <p>验证 Replan 结构性硬上限的三条契约：</p>
 * <ul>
 *   <li>DiagnosisContext 存在时逐轮自增，{@code round<=allowed} 放行（返回空 Map）；</li>
 *   <li>{@code round>allowed} 短路：返回含 {@code jump_to=end} 与收敛 {@link AssistantMessage} 的更新；</li>
 *   <li>DiagnosisContext 不可见时退化到 {@code config.context()} 兜底计数，上限仍生效。</li>
 * </ul>
 */
class ReplanGuardHookTest {

    @AfterEach
    void tearDown() {
        DiagnosisContext.end();
    }

    @Test
    void withinAllowedRoundsShouldPassThrough() throws Exception {
        DiagnosisContext.begin(null, null);
        ReplanGuardHook hook = new ReplanGuardHook(1); // allowed = 1 初始 + 1 Replan = 2
        RunnableConfig config = RunnableConfig.builder().build();

        Map<String, Object> r1 = hook.beforeAgent(null, config).get();
        assertTrue(r1.isEmpty(), "第 1 轮应放行");
        assertEquals(1, DiagnosisContext.current().getRound());

        Map<String, Object> r2 = hook.beforeAgent(null, config).get();
        assertTrue(r2.isEmpty(), "第 2 轮（allowed 内）应放行");
        assertEquals(2, DiagnosisContext.current().getRound());
    }

    @Test
    void exceedingAllowedRoundsShouldShortCircuitToEnd() throws Exception {
        DiagnosisContext.begin(null, null);
        ReplanGuardHook hook = new ReplanGuardHook(1); // allowed = 2
        RunnableConfig config = RunnableConfig.builder().build();

        hook.beforeAgent(null, config).get(); // round 1
        hook.beforeAgent(null, config).get(); // round 2
        Map<String, Object> r3 = hook.beforeAgent(null, config).get(); // round 3 > allowed

        assertEquals(JumpTo.end, r3.get("jump_to"), "超限必须 jump_to=end");
        Object messages = r3.get("messages");
        assertInstanceOf(List.class, messages, "超限必须注入 messages");
        List<?> list = (List<?>) messages;
        assertEquals(1, list.size());
        assertInstanceOf(AssistantMessage.class, list.get(0));
        String text = ((AssistantMessage) list.get(0)).getText();
        assertTrue(text.contains("最大再规划轮次上限"), "应含收敛提示: " + text);
    }

    @Test
    void fallbackCountsViaConfigContextWhenNoDiagnosisContext() throws Exception {
        assertNull(DiagnosisContext.current(), "本用例必须在无诊断上下文下运行");
        ReplanGuardHook hook = new ReplanGuardHook(0); // allowed = 1
        RunnableConfig config = RunnableConfig.builder().build();

        Map<String, Object> r1 = hook.beforeAgent(null, config).get();
        assertTrue(r1.isEmpty(), "兜底第 1 轮应放行");

        Map<String, Object> r2 = hook.beforeAgent(null, config).get();
        assertEquals(JumpTo.end, r2.get("jump_to"), "兜底第 2 轮超限应短路");
    }

    @Test
    void nameAndCanJumpToShouldBeStable() {
        ReplanGuardHook hook = new ReplanGuardHook(1);
        assertEquals("ReplanGuard", hook.getName());
        assertTrue(hook.canJumpTo().contains(JumpTo.end), "必须声明可跳转 end");
    }
}
