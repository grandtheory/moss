package io.github.grandtheory.moss.network.service.adapter.gateway;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

public final class GatewayFrameCodec {
    private static final JsonMapper MAPPER = JsonMapper.shared();

    private GatewayFrameCodec() {
    }

    public static Map<String, Object> parse(String json) {
        try {
            if (json == null || json.isBlank()) {
                return Map.of();
            }
            Map<String, Object> parsed = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
            return parsed == null ? Map.of() : parsed;
        } catch (JacksonException exception) {
            throw new IllegalArgumentException("invalid json frame", exception);
        }
    }

    public static String write(Map<String, Object> frame) {
        try {
            return MAPPER.writeValueAsString(frame == null ? Map.of() : frame);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot serialize frame", exception);
        }
    }

    public static String text(Map<String, Object> frame, String key) {
        Object value = frame.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** Reads an optional text field without trimming; absent/null stays null, non-string is invalid. */
    public static String rawText(Map<String, Object> frame, String key) {
        if (!frame.containsKey(key) || frame.get(key) == null) {
            return null;
        }
        Object value = frame.get(key);
        if (!(value instanceof String string)) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return string;
    }

    public static Map<String, Object> map(Map<String, Object> frame, String key) {
        if (!frame.containsKey(key) || frame.get(key) == null) {
            return null;
        }
        Object value = frame.get(key);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(key + " must be a JSON object");
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    public static Long longValue(Map<String, Object> frame, String key) {
        Object value = frame.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String string && !string.isBlank()) {
            try {
                return Long.parseLong(string.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static Boolean boolValue(Map<String, Object> frame, String key, Boolean fallback) {
        if (!frame.containsKey(key) || frame.get(key) == null) {
            return fallback;
        }
        Object value = frame.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String string && (string.equalsIgnoreCase("true") || string.equalsIgnoreCase("false"))) {
            return Boolean.parseBoolean(string);
        }
        throw new IllegalArgumentException(key + " must be a boolean");
    }

    public static Instant instantValue(Map<String, Object> frame, String key) {
        String value = text(frame, key);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(key + " must be ISO-8601 instant", exception);
        }
    }

    public static List<String> stringList(Map<String, Object> frame, String key) {
        if (!frame.containsKey(key) || frame.get(key) == null) {
            return List.of();
        }
        Object value = frame.get(key);
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(key + " must be a JSON array");
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String string) || string.isBlank()) {
                throw new IllegalArgumentException(key + " entries must be non-blank strings");
            }
            result.add(string);
        }
        return result;
    }
}
