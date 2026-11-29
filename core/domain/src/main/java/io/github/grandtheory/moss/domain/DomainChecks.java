package io.github.grandtheory.moss.domain;

import java.util.regex.Pattern;

/** 领域模型共用的前置条件；保证非法对象在构造时就失败。 */
final class DomainChecks {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.@-]+");

    private DomainChecks() {
    }

    static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return value;
    }

    /** 标识符会进入文件路径，必须限定字符集，避免 `a/./b` 与 `a/b` 归一化成同一目录。 */
    static String requireId(String value, String field) {
        requireText(value, field);
        if (!ID.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " 含非法字符: " + value);
        }
        return value;
    }

    static <T> T requirePresent(T value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " 不能为 null");
        }
        return value;
    }
}
