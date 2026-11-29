package io.github.grandtheory.moss.domain;

/** 领域模型共用的前置条件；保证非法对象在构造时就失败。 */
final class DomainChecks {

    private DomainChecks() {
    }

    static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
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
