package org.example.service;

import org.example.dto.OpsExperience;
import org.example.intent.DiagnosisScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 诊断经验草稿抽取器。
 *
 * <p>把多 Agent 产出的《告警分析报告》（固定 Markdown 模板）+ 本次诊断范围，
 * 尽力抽取为可编辑的 {@link OpsExperience} 草稿，供前端弹窗确认后沉淀为经验。</p>
 *
 * <p>抽取为「尽力而为」：模板章节缺失时对应字段留空，交由前端人工补全；
 * 报告为空或无法解析出任何「告警根因分析」章节时返回空列表（不弹窗）。</p>
 *
 * <p>纯函数式组件，不依赖大模型与外部服务，便于单元测试。</p>
 */
@Component
public class DiagnosisExperienceExtractor {

    private static final Logger logger = LoggerFactory.getLogger(DiagnosisExperienceExtractor.class);

    /** 二级标题前缀（"## "），用于切分报告章节 */
    private static final String H2_PREFIX = "## ";
    /** 三级标题前缀（"### "），用于切分子章节 */
    private static final String H3_PREFIX = "### ";

    /** 根因分析章节标题关键字 */
    private static final String ANALYSIS_KEYWORD = "告警根因分析";
    /** 处理方案章节标题关键字 */
    private static final String EXECUTION_KEYWORD = "处理方案执行";

    /** 从章节标题中抽取序号，如「告警根因分析1」→ 1 */
    private static final Pattern INDEX_PATTERN = Pattern.compile("(\\d+)");
    /** 从「告警详情」中解析受影响服务，如「- **受影响服务**: payment-service」 */
    private static final Pattern SERVICE_PATTERN =
            Pattern.compile("受影响服务\\*{0,2}\\s*[:：]\\s*(.+)");
    /** 指标证据行识别：数字 + 常见度量单位（百分比 / 时长 / 容量 / 计数） */
    private static final Pattern METRIC_LINE_PATTERN =
            Pattern.compile("\\d+(?:\\.\\d+)?\\s*(?:%|％|秒|分钟|小时|天|ms|毫秒|MB|GB|KB|次|个|核|倍|条)");
    /** 行首装饰性 emoji / 符号前缀（如 🔍 🛠️ 📋），归一时剥离 */
    private static final Pattern LEADING_EMOJI_PATTERN =
            Pattern.compile("^[\\p{So}\\p{Sk}\\uFE0F\\s]+");

    /** 由 Agent 诊断自动抽取的草稿来源标记 */
    private static final String SOURCE = "ai_ops_diagnosis";
    /** 草稿默认适用条件（待人工确认） */
    private static final String DEFAULT_APPLICABLE_CONDITION =
            "由诊断报告自动抽取，适用条件待人工确认";

    /**
     * 从诊断报告与范围抽取经验草稿列表。
     *
     * @param report 最终报告 Markdown 文本，可为空
     * @param scope  本次诊断范围，可为空（为空时服务名从报告解析）
     * @return 草稿列表（常见 1 条，多告警时多条）；无法抽取时返回空列表，绝不返回 null
     */
    public List<OpsExperience> extract(String report, DiagnosisScope scope) {
        List<OpsExperience> drafts = new ArrayList<>();
        if (report == null || report.isBlank()) {
            return drafts;
        }

        Map<String, Section> sections = splitLevel2Sections(report);
        // 处理方案章节按序号索引，便于与根因分析章节配对
        Map<String, Section> executionByIndex = new LinkedHashMap<>();
        for (Section s : sections.values()) {
            if (s.heading.contains(EXECUTION_KEYWORD)) {
                executionByIndex.put(indexOf(s.heading), s);
            }
        }

        int dropped = 0;
        for (Section s : sections.values()) {
            if (!s.heading.contains(ANALYSIS_KEYWORD)) {
                continue;
            }
            OpsExperience draft = new OpsExperience();
            draft.setAlertType(alertTypeFromHeading(s.heading));
            String body = s.body.toString();
            draft.setService(resolveService(scope, body));
            String symptom = subsection(body, "症状描述");
            draft.setSymptom(symptom);
            draft.setMetricsEvidence(extractMetricsEvidence(body, symptom));
            draft.setLogEvidence(subsection(body, "日志证据"));
            String rootCause = subsection(body, "根因结论");
            draft.setRootCause(rootCause);

            String action = null;
            Section exec = executionByIndex.get(indexOf(s.heading));
            if (exec != null) {
                String execBody = exec.body.toString();
                action = joinNonBlank(
                        subsection(execBody, "已执行的排查步骤"),
                        subsection(execBody, "处理建议"));
                draft.setAction(action);
                draft.setOutcome(subsection(execBody, "预期效果"));
            }

            // 质量控制：症状 / 根因 / 处置全空的近空草稿直接丢弃，避免前端弹出无内容卡片
            if (isBlank(symptom) && isBlank(rootCause) && isBlank(action)) {
                dropped++;
                continue;
            }

            draft.setSource(SOURCE);
            draft.setApplicableCondition(DEFAULT_APPLICABLE_CONDITION);
            drafts.add(draft);
        }

        logger.info("[experience-extract] 从诊断报告抽取到 {} 条经验草稿，丢弃近空草稿 {} 条",
                drafts.size(), dropped);
        return drafts;
    }

    // ==================== 内部实现 ====================

    /** 报告的一个二级章节（标题 + 正文） */
    private static final class Section {
        final String heading;
        final StringBuilder body = new StringBuilder();

        Section(String heading) {
            this.heading = heading;
        }
    }

    /**
     * 按二级标题（"## "）切分报告，返回「标题 → 章节」的有序映射。
     * 二级标题之前的前言（如 "# 告警分析报告"）归入以空字符串为键的章节，通常被忽略。
     */
    private Map<String, Section> splitLevel2Sections(String report) {
        Map<String, Section> sections = new LinkedHashMap<>();
        Section current = new Section("");
        sections.put("", current);
        int seq = 0;
        for (String rawLine : report.split("\n")) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.startsWith(H2_PREFIX) && !line.startsWith(H3_PREFIX)) {
                current = new Section(line.substring(H2_PREFIX.length()).trim());
                // 标题可能重复，用序号保证键唯一，同时保持插入顺序
                sections.put(current.heading + "#" + (seq++), current);
            } else {
                current.body.append(line).append('\n');
            }
        }
        return sections;
    }

    /**
     * 抽取子章节（"### 名称"）正文，直到下一个三级标题或章节结束。
     * 找不到时返回 null。
     */
    private String subsection(String body, String name) {
        if (body == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        boolean capturing = false;
        for (String rawLine : body.split("\n")) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.startsWith(H3_PREFIX)) {
                if (capturing) {
                    break;
                }
                if (line.substring(H3_PREFIX.length()).trim().contains(name)) {
                    capturing = true;
                }
                continue;
            }
            if (capturing) {
                sb.append(line).append('\n');
            }
        }
        return clean(sb.toString());
    }

    /** 从根因分析章节标题解析告警名，如「🔍 告警根因分析1 - HighCPUUsage」→ HighCPUUsage */
    private String alertTypeFromHeading(String heading) {
        int idx = heading.lastIndexOf(" - ");
        if (idx >= 0 && idx + 3 < heading.length()) {
            return clean(heading.substring(idx + 3));
        }
        return null;
    }

    /** 服务名：指定服务范围优先用 scope，否则从「告警详情」的「受影响服务」解析 */
    private String resolveService(DiagnosisScope scope, String body) {
        if (scope != null && scope.isSpecificService() && scope.getServiceName() != null
                && !scope.getServiceName().isBlank()) {
            return scope.getServiceName();
        }
        if (body != null) {
            for (String rawLine : body.split("\n")) {
                String line = rawLine.trim();
                Matcher m = SERVICE_PATTERN.matcher(line);
                if (m.find()) {
                    String svc = clean(m.group(1));
                    if (svc != null && !svc.isBlank()) {
                        return svc;
                    }
                }
            }
        }
        return null;
    }

    /** 从标题抽取序号字符串（用于配对根因分析与处理方案），无序号时返回标题本身 */
    private String indexOf(String heading) {
        Matcher m = INDEX_PATTERN.matcher(heading);
        return m.find() ? m.group(1) : heading;
    }

    /**
     * 抽取指标证据：报告模板无独立「指标证据」小节，故从「症状描述」与「告警详情」中
     * 提取含数值 / 百分比 / 时长的行，拼接为指标证据；无可提取行时返回 null。
     */
    private String extractMetricsEvidence(String body, String symptom) {
        List<String> hits = new ArrayList<>();
        collectMetricLines(symptom, hits);
        collectMetricLines(subsection(body, "告警详情"), hits);
        return hits.isEmpty() ? null : String.join("\n", hits);
    }

    /** 逐行收集命中指标模式的非空行（去重，保持首次出现顺序） */
    private void collectMetricLines(String text, List<String> hits) {
        if (text == null) {
            return;
        }
        for (String rawLine : text.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (METRIC_LINE_PATTERN.matcher(line).find() && !hits.contains(line)) {
                hits.add(line);
            }
        }
    }

    private boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    private String joinNonBlank(String a, String b) {
        boolean ha = a != null && !a.isBlank();
        boolean hb = b != null && !b.isBlank();
        if (ha && hb) {
            return a.trim() + "\n" + b.trim();
        }
        if (ha) {
            return a.trim();
        }
        if (hb) {
            return b.trim();
        }
        return null;
    }

    /** 去除首尾空白、Markdown 加粗标记与行首装饰 emoji，空串归一为 null */
    private String clean(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        // 去掉整体包裹的加粗星号
        while (t.startsWith("**") && t.endsWith("**") && t.length() >= 4) {
            t = t.substring(2, t.length() - 2).trim();
        }
        // 去掉行首装饰性 emoji / 符号前缀（如「🔍」「🛠️」）与多余空白
        t = LEADING_EMOJI_PATTERN.matcher(t).replaceFirst("").trim();
        return t.isEmpty() ? null : t;
    }
}
