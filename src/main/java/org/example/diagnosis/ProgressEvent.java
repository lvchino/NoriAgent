package org.example.diagnosis;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 结构化诊断进度事件。
 *
 * <p>诊断链路（DIAG_TASK）在编排期间通过工具切面推送本事件，前端据此渲染
 * 「当前正在排查哪个服务、调用了什么工具、已用时多少」，替代此前长时间的纯文本静默。
 * 事件序列化为 JSON 后经 SSE {@code type="progress"} 消息下发；前端解析失败时可回退使用
 * {@link #getText()} 纯文本，保证向后兼容。</p>
 */
public final class ProgressEvent {

    /** 采集实时指标/日志阶段 */
    public static final String PHASE_COLLECT = "COLLECT";
    /** 检索文档/历史经验阶段 */
    public static final String PHASE_RETRIEVE = "RETRIEVE";
    /** 编排流程阶段（预检/编排/提取报告等粗粒度提示） */
    public static final String PHASE_STAGE = "STAGE";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String phase;
    /** 触发本事件的工具名，如 queryPrometheusAlerts；STAGE 事件可为空 */
    private final String tool;
    /** 目标服务/资源或查询摘要，可为空 */
    private final String target;
    /** 附加说明，如「命中缓存」，可为空 */
    private final String detail;
    /** 人类可读摘要，前端不解析结构化字段时直接展示 */
    private final String text;
    /** 自诊断开始起的累计耗时（毫秒） */
    private final long elapsedMs;
    /** 是否命中请求级缓存（true 表示本次工具调用直接复用已采集结果，无实际 I/O） */
    private final boolean cached;
    /** 当前规划/执行轮次（0=编排前置阶段，1=首轮规划，>=2 表示 Replan 轮次） */
    private final int round;

    private ProgressEvent(String phase, String tool, String target, String detail, String text,
                          long elapsedMs, boolean cached, int round) {
        this.phase = phase;
        this.tool = tool;
        this.target = target;
        this.detail = detail;
        this.text = text;
        this.elapsedMs = elapsedMs;
        this.cached = cached;
        this.round = round;
    }

    /** 编排流程粗粒度阶段事件（elapsedMs 由前端计时器补充，此处置 0） */
    public static ProgressEvent stage(String text) {
        return new ProgressEvent(PHASE_STAGE, null, null, null, text, 0L, false, 0);
    }

    public static ProgressEvent of(String phase, String tool, String target, String detail, String text, long elapsedMs) {
        return new ProgressEvent(phase, tool, target, detail, text, elapsedMs, false, 0);
    }

    public static ProgressEvent of(String phase, String tool, String target, String detail, String text,
                                   long elapsedMs, boolean cached, int round) {
        return new ProgressEvent(phase, tool, target, detail, text, elapsedMs, cached, round);
    }

    public String getPhase() {
        return phase;
    }

    public String getTool() {
        return tool;
    }

    public String getTarget() {
        return target;
    }

    public String getDetail() {
        return detail;
    }

    public String getText() {
        return text;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public boolean isCached() {
        return cached;
    }

    public int getRound() {
        return round;
    }

    /**
     * 序列化为 JSON 字符串，供 SSE progress 消息承载。
     * 序列化异常时降级为仅含 text 的最小 JSON，绝不抛出（进度透出不得阻断主流程）。
     */
    public String toJson() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("phase", phase);
        if (tool != null) {
            map.put("tool", tool);
        }
        if (target != null) {
            map.put("target", target);
        }
        if (detail != null) {
            map.put("detail", detail);
        }
        map.put("elapsedMs", elapsedMs);
        map.put("cached", cached);
        map.put("round", round);
        map.put("text", text == null ? "" : text);
        try {
            return MAPPER.writeValueAsString(map);
        } catch (Exception e) {
            return "{\"phase\":\"" + (phase == null ? "" : phase) + "\",\"cached\":" + cached
                    + ",\"round\":" + round + ",\"text\":\"\"}";
        }
    }
}
