package io.github.grandtheory.moss.projectagent.api;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 日志/错误/事件中的路径脱敏：替换已知根目录与通用绝对路径。 */
public final class PathSanitizer {

    private static final Pattern UNIX_ABSOLUTE = Pattern.compile(
            "(?<![A-Za-z0-9])/(?:[A-Za-z0-9._-]+/)+[A-Za-z0-9._-]+");
    private static final Pattern WINDOWS_ABSOLUTE = Pattern.compile(
            "(?i)\\b[A-Za-z]:\\\\[^\\s\"']+");
    private static final Pattern HTTP_URL = Pattern.compile(
            "https?://[^\\s\"<>']+");

    private PathSanitizer() {
    }

    public static String sanitize(String message, String... roots) {
        if (message == null || message.isBlank()) {
            return message;
        }
        String sanitized = message;
        if (roots != null) {
            for (String root : roots) {
                if (root != null && !root.isBlank()) {
                    sanitized = sanitized.replace(root, "<path>");
                }
            }
        }
        StringBuilder out = new StringBuilder(sanitized.length());
        Matcher url = HTTP_URL.matcher(sanitized);
        int last = 0;
        while (url.find()) {
            out.append(sanitizePaths(sanitized.substring(last, url.start())));
            out.append(url.group());
            last = url.end();
        }
        out.append(sanitizePaths(sanitized.substring(last)));
        return out.toString();
    }

    private static String sanitizePaths(String value) {
        if (value.isEmpty()) {
            return value;
        }
        String sanitized = UNIX_ABSOLUTE.matcher(value).replaceAll("<path>");
        return WINDOWS_ABSOLUTE.matcher(sanitized).replaceAll("<path>");
    }
}
