package org.example.intent;

/**
 * Jev 客户端抽象。
 *
 * <p>抽离成接口的目的：</p>
 * <ul>
 *   <li>生产环境使用 {@link HttpJevClient} 走真实 HTTP；</li>
 *   <li>单元测试可注入内存 Fake，覆盖超时、异常、非法返回等场景，
 *       完全不依赖真实付费接口。</li>
 * </ul>
 */
public interface JevClient {

    /**
     * 同步调用 /v1/systemone。
     * 实现方需将网络/协议错误封装为 {@link JevClientException} 抛出，
     * 上层由 {@link IntentClassifier} 统一兜底。
     */
    JevResponse systemOne(JevRequest request) throws JevClientException;

    /** Jev 调用相关异常：网络、超时、HTTP 非 2xx、响应体解析失败等 */
    class JevClientException extends Exception {
        private static final long serialVersionUID = 1L;

        public JevClientException(String message) {
            super(message);
        }

        public JevClientException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
