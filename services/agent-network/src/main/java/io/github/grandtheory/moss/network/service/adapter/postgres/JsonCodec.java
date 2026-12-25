package io.github.grandtheory.moss.network.service.adapter.postgres;

import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

final class JsonCodec {
    private static final JsonMapper MAPPER = JsonMapper.shared();

    private JsonCodec() {
    }

    static String write(Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value == null ? Map.of() : value);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot serialize jsonb", exception);
        }
    }

    static Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
            return parsed == null ? Map.of() : parsed;
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot parse jsonb", exception);
        }
    }
}
