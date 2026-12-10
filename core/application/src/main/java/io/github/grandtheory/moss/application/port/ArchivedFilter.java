package io.github.grandtheory.moss.application.port;

import java.util.Locale;

/** Task 列表的归档过滤；没有工作流状态。 */
public enum ArchivedFilter {
    HIDE,
    ONLY,
    ALL;

    public static ArchivedFilter parse(String value) {
        if (value == null || value.isBlank() || "all".equalsIgnoreCase(value)) {
            return ALL;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "hide" -> HIDE;
            case "only" -> ONLY;
            default -> throw new IllegalArgumentException("archived 只接受 hide / only / all");
        };
    }
}
