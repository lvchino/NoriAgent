package org.example.intent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 诊断范围抽取器。
 *
 * <p>把用户问题解析为 {@link DiagnosisScope}。Jev 只负责意图分类，服务名与范围必须由本组件
 * 单独抽取并校验，避免把「模型返回的任意字符串」直接当作执行参数。</p>
 *
 * <p>抽取顺序（先命中的规则生效）：</p>
 * <ol>
 *   <li>显式全量关键词：「全部/所有/全量/所有活动告警/all active alerts」→ {@code ALL_ACTIVE_ALERTS}</li>
 *   <li>已知服务名精确匹配（大小写不敏感）→ {@code SPECIFIC_SERVICE(name)}，source=service-list</li>
 *   <li>常见服务命名模式（{@code xxx-service}、{@code xxx-api}、{@code 服务 xxx}）→ 抽取候选，
 *       若候选出现在已知服务列表中则采纳；否则仍保留为 {@code SPECIFIC_SERVICE(candidate)}，
 *       但 source=regex-unverified，交由下游明确反馈「无匹配告警」而不是扩散到全量。</li>
 *   <li>以上均不命中 → 返回 {@code null}，路由器应降级为 CLARIFY 处理，而不是猜测范围。</li>
 * </ol>
 *
 * <p>本组件是纯函数式的（无 I/O），便于单元测试；「已知服务列表」由调用方（通常是 DiagTaskChain）
 * 通过 Prometheus 当前活动告警预先构建。</p>
 */
@Component
public class DiagnosisScopeExtractor {

    private static final Logger logger = LoggerFactory.getLogger(DiagnosisScopeExtractor.class);

    /** 显式「全量」意图关键词；命中即 ALL_ACTIVE_ALERTS */
    private static final List<Pattern> ALL_PATTERNS = List.of(
            Pattern.compile("全部(的)?(当前)?(活动)?告警"),
            Pattern.compile("所有(的)?(当前)?(活动)?告警"),
            Pattern.compile("全量(的)?(当前)?(活动)?告警"),
            Pattern.compile("当前(所有|全部)(活动)?告警"),
            Pattern.compile("(?i)\\ball\\s+(active\\s+)?alerts?\\b"),
            Pattern.compile("(?i)\\ball\\s+currently\\s+(active|firing)\\s+alerts?\\b")
    );

    /** 常见服务命名后缀：xxx-service / xxx-api / xxx-gateway 等 */
    private static final Pattern SERVICE_SUFFIX_PATTERN =
            Pattern.compile("\\b([a-zA-Z][a-zA-Z0-9_]*(?:-[a-zA-Z0-9_]+)*-(?:service|api|gateway|worker|job|server))\\b");

    /** 中文表述：「服务 xxx」「xxx 服务」 */
    private static final Pattern SERVICE_KEYWORD_CN_PATTERN =
            Pattern.compile("服务\\s*([a-zA-Z][a-zA-Z0-9_\\-]*)");

    /** 排除的常见非服务词，避免把「服务器」「服务网格」等误抽取为服务名 */
    private static final Set<String> SERVICE_NAME_BLOCKLIST = Set.of(
            "server", "servers", "service", "services", "mesh", "grid"
    );

    /**
     * 从问题中抽取诊断范围。
     *
     * @param question       用户问题
     * @param knownServices  已知服务名列表（通常来自当前活动告警的 label 或 description），可为 null/空
     * @return 抽取到的 scope；无法可靠判断时返回 null，调用方应降级为 CLARIFY
     */
    public DiagnosisScope extract(String question, Collection<String> knownServices) {
        if (question == null || question.isBlank()) {
            return null;
        }
        String q = question.trim();
        String qLower = q.toLowerCase(Locale.ROOT);

        // 规则 1：显式「全量」意图
        for (Pattern p : ALL_PATTERNS) {
            if (p.matcher(q).find()) {
                return DiagnosisScope.allActiveAlerts("keyword:all");
            }
        }

        Set<String> normalizedKnown = normalizeKnownServices(knownServices);

        // 规则 2：已知服务名精确匹配（大小写不敏感）
        for (String svc : normalizedKnown) {
            // 使用词边界防止 "abc-service" 命中 "abc-service-foo"
            Pattern p = Pattern.compile("(?i)(?<![a-z0-9\\-])" + Pattern.quote(svc) + "(?![a-z0-9\\-])");
            if (p.matcher(q).find()) {
                return DiagnosisScope.specificService(svc, "service-list-match");
            }
        }

        // 规则 3：常见服务命名模式（xxx-service 等）
        String candidate = extractServiceCandidate(q);
        if (candidate != null) {
            String normalized = candidate.toLowerCase(Locale.ROOT);
            if (normalizedKnown.contains(normalized)) {
                return DiagnosisScope.specificService(normalized, "regex-verified");
            }
            // 未在已知列表中找到，仍保留候选但标记未验证；
            // 下游必须明确反馈「未匹配到告警」，绝不悄悄扩大为全量
            return DiagnosisScope.specificService(normalized, "regex-unverified");
        }

        // 规则 3b：中文「服务 xxx」表述
        Matcher mCn = SERVICE_KEYWORD_CN_PATTERN.matcher(q);
        if (mCn.find()) {
            String cand = mCn.group(1);
            if (cand != null && !cand.isBlank() && !SERVICE_NAME_BLOCKLIST.contains(cand.toLowerCase(Locale.ROOT))) {
                String normalized = cand.toLowerCase(Locale.ROOT);
                String src = normalizedKnown.contains(normalized) ? "cn-keyword-verified" : "cn-keyword-unverified";
                return DiagnosisScope.specificService(normalized, src);
            }
        }

        logger.debug("[intent-scope] cannot determine scope from question (len={})", qLower.length());
        return null;
    }

    /**
     * 从告警 JSON/描述文本中提取服务名集合，用于构建「已知服务列表」。
     * 使用与 {@link #SERVICE_SUFFIX_PATTERN} 相同的规则，避免误抽普通英文词。
     */
    public Set<String> extractKnownServicesFromAlerts(Collection<String> alertTexts) {
        Set<String> services = new LinkedHashSet<>();
        if (alertTexts == null) {
            return services;
        }
        for (String text : alertTexts) {
            if (text == null || text.isEmpty()) {
                continue;
            }
            Matcher m = SERVICE_SUFFIX_PATTERN.matcher(text);
            while (m.find()) {
                String svc = m.group(1).toLowerCase(Locale.ROOT);
                if (!SERVICE_NAME_BLOCKLIST.contains(svc)) {
                    services.add(svc);
                }
            }
        }
        return services;
    }

    // ==================== 内部实现 ====================

    private static Set<String> normalizeKnownServices(Collection<String> knownServices) {
        Set<String> result = new LinkedHashSet<>();
        if (knownServices == null) {
            return result;
        }
        for (String s : knownServices) {
            if (s == null) {
                continue;
            }
            String trimmed = s.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && !SERVICE_NAME_BLOCKLIST.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String extractServiceCandidate(String q) {
        Matcher m = SERVICE_SUFFIX_PATTERN.matcher(q);
        List<String> candidates = new ArrayList<>();
        while (m.find()) {
            String c = m.group(1);
            if (c != null && !SERVICE_NAME_BLOCKLIST.contains(c.toLowerCase(Locale.ROOT))) {
                candidates.add(c);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        // 只取第一个候选；如果问题里出现多个服务名，说明范围本身不明确，
        // 交由下游 CLARIFY 或让用户显式指定
        if (candidates.size() > 1) {
            logger.debug("[intent-scope] multiple service candidates found ({}), picking first", candidates.size());
        }
        return candidates.get(0);
    }
}
