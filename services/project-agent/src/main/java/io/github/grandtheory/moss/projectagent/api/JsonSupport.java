package io.github.grandtheory.moss.projectagent.api;

import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Project Agent 统一 Jackson 入口（Jackson 3：tools.jackson）。 */
public final class JsonSupport {

    public static final JsonMapper MAPPER = JsonMapper.builder().build();

    private JsonSupport() {
    }

    public static String toJson(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    public static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        return MAPPER.readTree(json);
    }

    public static Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        JsonNode node = MAPPER.readTree(json);
        if (node == null || !node.isObject()) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = MAPPER.convertValue(node, Map.class);
        return map;
    }

    public static Object parseValueOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        JsonNode node = MAPPER.readTree(json);
        if (node == null || node.isNull()) {
            return null;
        }
        return MAPPER.convertValue(node, Object.class);
    }
}
