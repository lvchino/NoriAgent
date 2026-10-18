
package org.example.config;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 本地兜底工具配置。
 *
 * <p>当 MCP 客户端关闭（{@code spring.ai.mcp.client.enabled=false}，仓库默认值）时，
 * 没有任何组件提供 {@link ToolCallbackProvider}，而 {@code ChatService}/{@code ChatController}
 * 对其是强制注入，缺失会导致启动失败。此处提供一个空实现兜底，使项目在 Mock/本地模式下开箱即启动。</p>
 *
 * <p>用 {@link ConditionalOnProperty} 而非 {@code @Profile}：不再依赖手动激活 profile；
 * 且仅在 MCP 关闭时生效——MCP 开启（真实环境）时本 bean 不注册，由 MCP 自动配置提供真实工具，
 * 二者互斥，避免空实现顶掉 MCP 工具。</p>
 */
@Configuration
@ConditionalOnProperty(prefix = "spring.ai.mcp.client", name = "enabled", havingValue = "false", matchIfMissing = true)
public class LocalToolConfig {

    @Bean
    @ConditionalOnMissingBean(ToolCallbackProvider.class)
    public ToolCallbackProvider localToolCallbackProvider() {
        return () -> new ToolCallback[0];
    }
}
