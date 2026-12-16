package cn.grandtheory.moss.notifications;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 解析 Portal SSE 长连接：逐行读取 event/data/id，通知事件交给监听器。 */
public final class SseStreamClient {

    public static final int ENDED = 0;
    public static final int UNAUTHORIZED = 1;
    public static final int DISABLED = 2;

    public interface Listener {
        void onConnected();

        void onNotification(NotificationPayload payload);
    }

    public static final class NotificationPayload {
        public final String eventId;
        public final String kind;
        public final String title;
        public final String body;
        public final String targetType;
        public final String sessionId;
        public final String taskId;

        NotificationPayload(String eventId, String kind, String title, String body,
                            String targetType, String sessionId, String taskId) {
            this.eventId = eventId;
            this.kind = kind;
            this.title = title;
            this.body = body;
            this.targetType = targetType;
            this.sessionId = sessionId;
            this.taskId = taskId;
        }
    }

    private volatile boolean closed;
    private volatile HttpURLConnection connection;

    public void close() {
        closed = true;
        HttpURLConnection current = connection;
        if (current != null) {
            try {
                current.disconnect();
            } catch (Exception ignored) {
                // 连接已关闭。
            }
        }
    }

    public int connect(Context context, String token, Listener listener)
            throws IOException {
        if (closed) {
            return ENDED;
        }
        String base = NotificationTargets.baseUrl(context);
        if (base == null) {
            throw new IOException("base url missing");
        }
        URL url = new URL(base + "portal/notifications/device/stream");
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("https required");
        }
        HttpURLConnection current = (HttpURLConnection) url.openConnection();
        connection = current;
        if (closed) {
            current.disconnect();
            connection = null;
            return ENDED;
        }
        try {
            current.setConnectTimeout(15000);
            current.setReadTimeout(35000);
            current.setRequestMethod("GET");
            current.setRequestProperty("Accept", "text/event-stream");
            current.setRequestProperty("Cache-Control", "no-cache");
            current.setRequestProperty("Connection", "keep-alive");
            current.setRequestProperty("Accept-Encoding", "identity");
            current.setRequestProperty("Authorization", "Bearer " + token);
            current.setRequestProperty("X-Moss-Notifications-Enabled", "1");
            int status = current.getResponseCode();
            if (status == 401) {
                return UNAUTHORIZED;
            }
            if (status == 403) {
                return DISABLED;
            }
            if (status != 200) {
                throw new IOException("stream status " + status);
            }
            listener.onConnected();
            InputStream input = current.getInputStream();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            String event = null;
            StringBuilder data = null;
            String line;
            while (!closed && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if ("notification".equals(event) && data != null) {
                        NotificationPayload payload = parse(data.toString());
                        if (payload != null) {
                            listener.onNotification(payload);
                        }
                    }
                    event = null;
                    data = null;
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                int separator = line.indexOf(':');
                String field = separator >= 0 ? line.substring(0, separator) : line;
                String value = separator >= 0 ? line.substring(separator + 1) : "";
                if (value.startsWith(" ")) {
                    value = value.substring(1);
                }
                if ("event".equals(field)) {
                    event = value;
                } else if ("data".equals(field)) {
                    if (data == null) {
                        data = new StringBuilder();
                    } else if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(value);
                }
            }
            return ENDED;
        } finally {
            current.disconnect();
            if (connection == current) {
                connection = null;
            }
        }
    }

    private static NotificationPayload parse(String json) {
        try {
            JSONObject root = new JSONObject(json);
            String eventId = root.optString("eventId", "");
            if (eventId.isEmpty()) {
                return null;
            }
            JSONObject target = root.optJSONObject("target");
            String targetType = target == null ? "MAIN" : target.optString("type", "MAIN");
            String sessionId = nullable(target, "sessionId");
            String taskId = nullable(target, "taskId");
            return new NotificationPayload(
                    eventId,
                    root.optString("kind", "MAIN_COMPLETED"),
                    root.optString("title", ""),
                    root.optString("body", ""),
                    targetType,
                    sessionId,
                    taskId);
        } catch (Exception failure) {
            return null;
        }
    }

    private static String nullable(JSONObject object, String key) {
        if (object == null || object.isNull(key)) {
            return null;
        }
        String value = object.optString(key, null);
        return value == null || value.isEmpty() ? null : value;
    }
}
