package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

final class Checks {
    private Checks() {
    }

    static String text(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, field + " must not be blank");
        }
        return value;
    }

    static String optional(String value, String field) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    static <T> T present(T value, String field) {
        if (value == null) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, field + " must not be null");
        }
        return value;
    }

    static Instant instant(Instant value, String field) {
        return present(value, field);
    }

    /** Immutable snapshot that preserves JSON null values inside opaque objects. */
    static Map<String, Object> immutableMap(Map<String, Object> value) {
        return value == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }
}
