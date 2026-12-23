package cn.grandtheory.moss.notifications;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 发往 Moss Portal 的设备 API；只允许 HTTPS，失败抛出带状态与错误码的异常。 */
public final class NotificationApiClient {

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;

    private NotificationApiClient() {
    }

    public static final class ApiException extends Exception {
        public final int status;
        public final String code;

        public ApiException(int status, String code) {
            super("api " + status + " " + code);
            this.status = status;
            this.code = code;
        }
    }

    public static final class PairResult {
        public final String deviceId;
        public final String deviceToken;

        PairResult(String deviceId, String deviceToken) {
            this.deviceId = deviceId;
            this.deviceToken = deviceToken;
        }
    }

    public static PairResult pair(Context context, String code, String deviceName)
            throws IOException, ApiException {
        JSONObject body = new JSONObject();
        try {
            body.put("code", code);
            body.put("deviceName", deviceName);
        } catch (Exception failure) {
            throw new IOException("cannot build pair request");
        }
        JSONObject response = post(context, "portal/notifications/device/pair",
                body, null);
        String deviceId = response.optString("deviceId", "");
        String deviceToken = response.optString("deviceToken", "");
        if (deviceId.isEmpty() || deviceToken.isEmpty()) {
            throw new IOException("pair response incomplete");
        }
        return new PairResult(deviceId, deviceToken);
    }

    public static void pairDenied(Context context, String code, String reason)
            throws IOException, ApiException {
        JSONObject body = new JSONObject();
        try {
            body.put("code", code);
            body.put("reason", reason);
        } catch (Exception failure) {
            throw new IOException("cannot build deny request");
        }
        post(context, "portal/notifications/device/pair-denied", body, null);
    }

    public static boolean postStatus(Context context, String token, boolean enabled)
            throws IOException, ApiException {
        JSONObject body = new JSONObject();
        try {
            body.put("notificationsEnabled", enabled);
        } catch (Exception failure) {
            throw new IOException("cannot build status request");
        }
        JSONObject response = post(context, "portal/notifications/device/status",
                body, token);
        return response.optBoolean("notificationsEnabled", enabled) == enabled;
    }

    public static boolean postAck(Context context, String token, String eventId)
            throws IOException, ApiException {
        JSONObject body = new JSONObject();
        try {
            body.put("eventIds", new org.json.JSONArray().put(eventId));
        } catch (Exception failure) {
            throw new IOException("cannot build ack request");
        }
        post(context, "portal/notifications/device/ack", body, token);
        return true;
    }

    static JSONObject post(
            Context context, String path, JSONObject body, String token)
            throws IOException, ApiException {
        String base = NotificationTargets.baseUrl(context);
        if (base == null) {
            throw new IOException("base url missing");
        }
        URL url = new URL(base + path);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("https required");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json");
            if (token != null) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
            }
            byte[] payload = body == null
                    ? new byte[0]
                    : body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            String text = stream == null ? "" : readAll(stream);
            if (status < 200 || status >= 300) {
                String code = "E_FAILED";
                try {
                    code = new JSONObject(text).optString("error", "E_FAILED");
                } catch (Exception ignored) {
                    // 错误体不是 JSON 时保留通用错误码。
                }
                throw new ApiException(status, code);
            }
            return text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } catch (ApiException failure) {
            throw failure;
        } catch (org.json.JSONException failure) {
            throw new IOException("invalid api response");
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        try (InputStream input = stream;
             ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int read;
            while ((read = input.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            return buffer.toString(StandardCharsets.UTF_8.name());
        }
    }
}
