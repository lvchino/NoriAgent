package org.example.router;

/**
 * 累积式输出实现，用于 /chat 同步返回。
 *
 * <p>把所有 {@link #sendContent(String)} 的增量拼接为完整答案，
 * 供控制器一次性返回；错误信息单独记录，便于同步响应区分成功/失败。</p>
 */
public class AccumulatingChatStreamSink implements ChatStreamSink {

    private final StringBuilder contentBuffer = new StringBuilder();
    private String errorMessage;
    private boolean done;

    @Override
    public void sendContent(String chunk) {
        if (chunk != null && !chunk.isEmpty()) {
            contentBuffer.append(chunk);
        }
    }

    /** 同步返回场景无需阶段进度（一次性返回完整报告），忽略 */
    @Override
    public void sendProgress(String stage) {
        // no-op
    }

    /** 同步返回场景不存在长连接，无需心跳，忽略 */
    @Override
    public void sendHeartbeat() {
        // no-op
    }

    @Override
    public void sendError(String message) {
        this.errorMessage = message;
    }

    @Override
    public void sendDone() {
        this.done = true;
    }

    /** 累积的完整答案 */
    public String getFullAnswer() {
        return contentBuffer.toString();
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public boolean hasError() {
        return errorMessage != null;
    }

    public boolean isDone() {
        return done;
    }
}
