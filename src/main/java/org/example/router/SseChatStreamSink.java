package org.example.router;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.example.diagnosis.ProgressEvent;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 {@link SseEmitter} 的流式输出实现，用于 /chat_stream。
 *
 * <p>复用 ChatController 中已有的 SSE 消息格式（{@code {type, data}}），
 * 保证前端无需改动即可接收三条链路的统一输出。</p>
 *
 * <p>本实现负责在完成/出错时关闭 emitter，链路实现无需关心生命周期。</p>
 */
public class SseChatStreamSink implements ChatStreamSink {

    private static final Logger logger = LoggerFactory.getLogger(SseChatStreamSink.class);

    private final SseEmitter emitter;
    /** SSE 消息体格式，与 ChatController.SseMessage 保持一致 */
    private final SseMessageFactory messageFactory;
    /** 是否已发送业务完成标记 done */
    private volatile boolean completed;
    /** 连接是否已不可用（首次发送失败后置位，后续发送全部跳过） */
    private volatile boolean unavailable;
    /** 确保发送失败只记录一次日志，避免刷屏 */
    private final AtomicBoolean failureLogged = new AtomicBoolean(false);

    public SseChatStreamSink(SseEmitter emitter, SseMessageFactory messageFactory) {
        this.emitter = emitter;
        this.messageFactory = messageFactory;
    }

    @Override
    public void sendContent(String chunk) {
        if (completed || unavailable || chunk == null || chunk.isEmpty()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.content(chunk), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            markUnavailable("content", e);
        }
    }

    @Override
    public void sendProgress(String stage) {
        if (completed || unavailable || stage == null || stage.isEmpty()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.progress(stage), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            markUnavailable("progress", e);
        }
    }

    @Override
    public void sendProgressEvent(ProgressEvent event) {
        if (completed || unavailable || event == null) {
            return;
        }
        try {
            // 以 type="progress" 下发结构化事件 JSON；前端解析失败时可回退按纯文本展示
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.progressEvent(event.toJson()), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            markUnavailable("progress", e);
        }
    }

    @Override
    public void sendHeartbeat() {
        sendHeartbeat(0L);
    }

    @Override
    public void sendHeartbeat(long elapsedSeconds) {
        if (completed || unavailable) {
            return;
        }
        try {
            // 以数据帧（而非注释帧）下发心跳，既保活又让前端可见已执行秒数
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.heartbeat(elapsedSeconds), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // 心跳发送失败往往意味着客户端已断开，这是发现断连的关键时机
            markUnavailable("heartbeat", e);
        }
    }

    @Override
    public void sendError(String errorMessage) {
        if (completed || unavailable) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.error(errorMessage), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            markUnavailable("error", e);
        }
    }

    @Override
    public void sendExperience(String json) {
        if (completed || unavailable || json == null || json.isEmpty()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.experience(json), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            markUnavailable("experience", e);
        }
    }

    @Override
    public void sendDone() {
        if (completed || unavailable) {
            return;
        }
        completed = true;
        try {
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(messageFactory.done(), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (IOException | IllegalStateException e) {
            markUnavailable("done", e);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // emitter 可能已完成，忽略
            }
        }
    }

    /**
     * 首次发送失败后标记连接不可用，后续所有发送直接跳过，
     * 避免像之前那样对同一条死连接重复报 90+ 次 send failed。
     * 只记录一次 WARN，附带失败的发送阶段与异常类名（不含堆栈，避免噪声）。
     */
    private void markUnavailable(String phase, Exception e) {
        unavailable = true;
        if (failureLogged.compareAndSet(false, true)) {
            logger.warn("[router-sse] SSE 连接不可用(phase={}, err={})，后续发送将跳过。"
                            + "注意：这只说明发送失败，不能据此断定原因（可能是客户端断开、异步超时或其它发送错误）",
                    phase, e.getClass().getSimpleName());
        }
    }

    /** 连接是否已不可用（发送失败/已断开）。供控制器区分「诊断成功」与「SSE 送达成功」 */
    public boolean isUnavailable() {
        return unavailable;
    }

    /** 由调用方（ChatController）注入具体消息构造逻辑，避免 router 包依赖 controller 内部类 */
    public interface SseMessageFactory {
        Object content(String data);
        Object progress(String stage);
        Object progressEvent(String json);
        Object error(String message);
        Object experience(String data);
        Object heartbeat(long elapsedSeconds);
        Object done();
    }
}
