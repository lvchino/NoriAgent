package org.example.service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 敏感数据脱敏工具
 * 运维经验入库前对日志证据、指标证据等字段做脱敏，避免密码/密钥/Token/凭据写入持久化存储。
 */
public final class SensitiveDataMasker {

    private static final String MASK = "***MASKED***";

    /** key=value / key: value 形式的凭据字段 */
    private static final Pattern KV_CREDENTIAL = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|token|api[-_]?key|access[-_]?key|secret[-_]?key|private[-_]?key|credential|authorization)\\b(\\s*[:=]\\s*)(\"?)([^\\s,;\"'}\\]]+)");

    /** Bearer Token */
    private static final Pattern BEARER = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9._\\-]+");

    /** JWT 形态字符串 */
    private static final Pattern JWT = Pattern.compile(
            "\\beyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{4,}\\.[A-Za-z0-9_\\-]{4,}\\b");

    /** AWS 风格 Access Key ID */
    private static final Pattern AWS_AKID = Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b");

    private static final List<Pattern> PATTERNS = List.of(KV_CREDENTIAL, BEARER, JWT, AWS_AKID);

    private SensitiveDataMasker() {
        // 工具类，禁止实例化
    }

    /**
     * 对文本脱敏
     *
     * @param text 原始文本
     * @return 脱敏后的文本（入参为 null 时原样返回）
     */
    public static String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        result = KV_CREDENTIAL.matcher(result).replaceAll(m -> m.group(1) + m.group(2) + m.group(3) + MASK);
        result = BEARER.matcher(result).replaceAll("Bearer " + MASK);
        result = JWT.matcher(result).replaceAll(MASK);
        result = AWS_AKID.matcher(result).replaceAll(MASK);
        return result;
    }

    /**
     * 检测文本中是否疑似包含敏感凭据
     */
    public static boolean containsSensitive(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (Pattern pattern : PATTERNS) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }
}
