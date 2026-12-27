package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.domain.CommandRequest;
import io.github.grandtheory.moss.network.service.domain.CommandFrame;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class RequestHashing {
    private RequestHashing() {
    }

    public static String hash(CommandRequest request) {
        return hash(request.operation(), request.args(), request.headers());
    }

    public static String hash(CommandFrame frame) {
        return hash(frame.operation(), frame.args(), frame.headers());
    }

    public static String hash(String operation, Map<String, Object> args, Map<String, Object> headers) {
        String canonical = operation + "|" + canonical(args) + "|" + canonical(headers);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String canonical(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?> map) {
            List<String> keys = new ArrayList<>();
            for (Object key : map.keySet()) {
                keys.add(String.valueOf(key));
            }
            keys.sort(String::compareTo);
            StringBuilder builder = new StringBuilder("{");
            for (String key : keys) {
                builder.append(quote(key)).append(':').append(canonical(map.get(key))).append(',');
            }
            return builder.append('}').toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder builder = new StringBuilder("[");
            for (Object item : list) {
                builder.append(canonical(item)).append(',');
            }
            return builder.append(']').toString();
        }
        if (value instanceof String string) {
            return quote(string);
        }
        return String.valueOf(value);
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
