package org.example.router;

import org.example.diagnosis.ProgressEvent;

/**
 * 聊天输出统一抽象。
 *
 * <p>三条链路（DOC_QA→RAG、LIVE_QA→ReAct、DIAG_TASK→诊断）共用同一套输出语义，
 * 由本接口屏蔽「同步返回」与「SSE 流式」两种传输方式的差异：</p>
 * <ul>
 *   <li>{@link SseChatStreamSink}：包装 {@code SseEmitter}，用于 /chat_stream；</li>
 *   <li>{@link AccumulatingChatStreamSink}：累积完整答案，用于 /chat 同步返回。</li>
 * </ul>
 *
 * <p>链路实现只面向本接口输出，不感知底层是 SSE 还是同步响应，从而统一错误处理与会话历史。</p>
 */
public interface ChatStreamSink {

    /** 输出一段内容增量（前端逐块渲染） */
    void sendContent(String chunk);

    /**
     * 输出阶段进度提示（前端单独展示，不计入最终回答正文）。
     * 用于长耗时链路（如 DIAG_TASK）在预检/编排/生成报告等阶段反馈进展。
     */
    void sendProgress(String stage);

    /**
     * 输出结构化进度事件（工具名/目标服务/已用时等），供前端渲染细粒度进展。
     * 默认实现降级为纯文本 {@link #sendProgress(String)}，仅 SSE 链路需要覆写为结构化下发。
     */
    default void sendProgressEvent(ProgressEvent event) {
        if (event != null) {
            sendProgress(event.getText());
        }
    }

    /**
     * 发送一次心跳，维持长耗时期间的连接活性并及早发现断连。
     * 心跳不进入回答正文，前端应忽略其内容。
     */
    void sendHeartbeat();

    /**
     * 发送一次心跳并携带已执行秒数，前端据此展示「已执行 Xs」计时器。
     * 默认委托无参 {@link #sendHeartbeat()}，SSE 链路覆写为可见的数据帧。
     */
    default void sendHeartbeat(long elapsedSeconds) {
        sendHeartbeat();
    }

    /** 输出错误信息；调用后通常紧跟 {@link #sendDone()} 或由实现自动完成 */
    void sendError(String errorMessage);

    /**
     * 输出经验草稿事件（JSON 字符串），供前端在诊断完成后弹窗确认是否沉淀。
     * 默认空实现：仅 SSE 链路需要推送，同步返回链路可忽略。
     * 必须在 {@link #sendDone()} 之前调用，否则连接已关闭无法送达。
     */
    default void sendExperience(String json) {
        // no-op by default
    }

    /** 输出完成标记，结束本次响应 */
    void sendDone();
}
