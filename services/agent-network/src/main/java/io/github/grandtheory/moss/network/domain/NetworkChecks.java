package io.github.grandtheory.moss.network.domain;

/** Agent Network 领域层的最小前置条件；不依赖 Moss 业务领域或 DSH。 */
final class NetworkChecks {

    private NetworkChecks() {
    }

    static String text(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return value;
    }

    static <T> T present(T value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " 不能为 null");
        }
        return value;
    }
}
