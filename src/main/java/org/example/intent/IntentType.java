package org.example.intent;

/**
 * 入口意图类型。
 *
 * <p>模型返回的任意字符串必须先经过 {@link #fromChoice(String)} 显式转换为本枚举，
 * 才能被后续程序逻辑使用，防止未受控字符串直接决定执行流程。</p>
 *
 * <p>{@link #UNKNOWN} 不是 Jev 的合法返回值，而是项目内用于兜底的内部状态：
 * 当调用失败、超时或模型返回了不在 4 类白名单内的值时使用。</p>
 */
public enum IntentType {

    /** 询问运维文档中已有的知识、定义或操作流程 */
    DOC_QA,

    /** 需要查询当前状态，或围绕明确对象回答一个具体运维问题 */
    LIVE_QA,

    /** 完整排查任务：覆盖多目标，或要求输出系统性根因/影响/建议/报告 */
    DIAG_TASK,

    /** 缺少必要对象或目标，无法可靠判断 */
    CLARIFY,

    /** 内部分类失败/未知兜底，不是 Jev 合法返回值 */
    UNKNOWN;

    /**
     * 严格解析：只接受白名单内的 4 种值（大小写不敏感），
     * 其他一律映射为 {@link #UNKNOWN}，绝不抛异常，也绝不接受任意字符串。
     */
    public static IntentType fromChoice(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        String normalized = raw.trim();
        if (normalized.isEmpty()) {
            return UNKNOWN;
        }
        for (IntentType type : values()) {
            if (type == UNKNOWN) {
                continue;
            }
            if (type.name().equalsIgnoreCase(normalized)) {
                return type;
            }
        }
        return UNKNOWN;
    }
}
