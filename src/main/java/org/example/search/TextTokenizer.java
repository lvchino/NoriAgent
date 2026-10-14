package org.example.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量文本分词器
 * 用于关键词索引与运维经验索引的切词，不依赖外部服务：
 * 1. 拉丁/数字词元：保留词内部的 - _ . 以便精确召回服务名（payment-service）、
 *    错误码（ORA-00600）、版本号（v1.2.3）等术语，统一转小写；
 * 2. 中文（CJK）连续串：同时产出单字与二元组（bigram），保证长短查询都能命中。
 */
public final class TextTokenizer {

    /** 拉丁/数字词元，允许内部连字符、下划线与点 */
    private static final Pattern LATIN_TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._\\-]*");

    /** 中日韩统一表意文字连续串 */
    private static final Pattern CJK_RUN = Pattern.compile("[\\u4e00-\\u9fff]+");

    private TextTokenizer() {
        // 工具类，禁止实例化
    }

    /**
     * 切词
     *
     * @param text 原始文本
     * @return 词元列表（可能为空，不会为 null）
     */
    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return tokens;
        }

        // 1. 拉丁/数字词元（含内部 - _ .），去掉首尾悬挂标点并转小写
        Matcher latinMatcher = LATIN_TOKEN.matcher(text);
        while (latinMatcher.find()) {
            String token = stripEdgePunctuation(latinMatcher.group()).toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }

        // 2. 中文连续串：单字 + bigram
        Matcher cjkMatcher = CJK_RUN.matcher(text);
        while (cjkMatcher.find()) {
            String run = cjkMatcher.group();
            for (int i = 0; i < run.length(); i++) {
                tokens.add(run.substring(i, i + 1));
                if (i < run.length() - 1) {
                    tokens.add(run.substring(i, i + 2));
                }
            }
        }

        return tokens;
    }

    /**
     * 去掉词元首尾的悬挂标点（如句尾的 "service." -> "service"），保留词内部标点
     */
    private static String stripEdgePunctuation(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && isEdgePunctuation(token.charAt(start))) {
            start++;
        }
        while (end > start && isEdgePunctuation(token.charAt(end - 1))) {
            end--;
        }
        return token.substring(start, end);
    }

    private static boolean isEdgePunctuation(char c) {
        return c == '.' || c == '-' || c == '_';
    }
}
