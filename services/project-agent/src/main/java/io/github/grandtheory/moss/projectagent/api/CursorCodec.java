package io.github.grandtheory.moss.projectagent.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/** 列表游标：不透明 Base64URL 编码 "<scope>\n<instant>\n<id>"，绑定 operation 与过滤条件。 */
public final class CursorCodec {

    public record Cursor(Instant at, String id) {
    }

    private CursorCodec() {
    }

    public static String encode(String scope, Instant at, String id) {
        String raw = (scope == null ? "" : scope) + "\n" + at + "\n" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String cursor, String expectedScope) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(cursor);
            String raw = new String(bytes, StandardCharsets.UTF_8);
            String[] parts = raw.split("\n", 3);
            if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank()
                    || parts[2].isBlank()) {
                throw new IllegalArgumentException("cursor 格式非法");
            }
            if (!parts[0].equals(expectedScope == null ? "" : expectedScope)) {
                throw ErrorCodes.error(ErrorCodes.VALIDATION, "cursor 不属于当前过滤条件");
            }
            Instant at = Instant.parse(parts[1]);
            return new Cursor(at, parts[2]);
        } catch (OperationException mismatch) {
            throw mismatch;
        } catch (RuntimeException invalid) {
            throw ErrorCodes.error(ErrorCodes.VALIDATION, "cursor 非法");
        }
    }

    /** 排序为 (at DESC, id ASC) 时判断 item 是否严格位于 cursor 之后。 */
    public static boolean after(Instant at, String id, Cursor cursor) {
        if (cursor == null) {
            return true;
        }
        int byAt = at.compareTo(cursor.at());
        if (byAt < 0) {
            return true;
        }
        return byAt == 0 && id.compareTo(cursor.id()) > 0;
    }
}
