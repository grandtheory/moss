package io.github.grandtheory.moss.domain;

/** 本地项目相对目录规则：Control 与 Node Agent 共用同一投影，Node 为最终裁决。 */
public final class ProjectDirRules {

    public static final String PROJECTS = "projects";
    public static final int SLUG_MAX_CODE_POINTS = 40;
    public static final int MAX_PATH_CODE_POINTS = 255;
    public static final int MAX_SEGMENTS = 8;

    public static final String INVALID = "E_PROJECT_DIR_INVALID";
    public static final String ABSOLUTE = "E_PROJECT_DIR_ABSOLUTE";
    public static final String TRAVERSAL = "E_PROJECT_DIR_TRAVERSAL";

    private ProjectDirRules() {
    }

    public record Validation(boolean valid, String normalized, String code) {
    }

    /** 项目名称 → 目录 slug：保留中文/字母/数字，其余转 -，合并/去首尾 -，截断 40，空则 project。 */
    public static String slug(String projectName) {
        String source = projectName == null ? "" : projectName.trim();
        StringBuilder out = new StringBuilder();
        boolean lastDash = false;
        int codePoints = 0;
        for (int i = 0; i < source.length() && codePoints < SLUG_MAX_CODE_POINTS; ) {
            int cp = source.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                out.appendCodePoint(cp);
                lastDash = false;
                codePoints++;
            } else if (!lastDash && out.length() > 0) {
                out.append('-');
                lastDash = true;
                codePoints++;
            }
        }
        String cleaned = out.toString();
        while (cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        return cleaned.isEmpty() ? "project" : cleaned;
    }

    /** 自动目录的基准相对路径（不含冲突后缀）。 */
    public static String autoDir(String projectName) {
        return PROJECTS + "/" + slug(projectName);
    }

    /** 内部防御性校验；用户界面不提供目录输入，此函数用于服务端生成结果与节点端最终裁决。 */
    public static Validation validateRelative(String raw) {
        if (raw == null) {
            return new Validation(false, null, INVALID);
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return new Validation(false, null, INVALID);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0' || c < 0x20 || c == 0x7f) {
                return new Validation(false, null, INVALID);
            }
        }
        if (value.startsWith("~")) {
            return new Validation(false, null, INVALID);
        }
        String slashed = value.replace('\\', '/');
        if (slashed.matches("^[A-Za-z]:.*") || slashed.startsWith("/")) {
            return new Validation(false, null, ABSOLUTE);
        }
        String[] segments = slashed.split("/", -1);
        if (segments.length > MAX_SEGMENTS) {
            return new Validation(false, null, INVALID);
        }
        for (String segment : segments) {
            if (segment.isEmpty()) {
                return new Validation(false, null, INVALID);
            }
            if (segment.equals(".") || segment.equals("..")) {
                return new Validation(false, null, TRAVERSAL);
            }
        }
        String normalized = String.join("/", segments);
        if (normalized.codePointCount(0, normalized.length()) > MAX_PATH_CODE_POINTS) {
            return new Validation(false, null, INVALID);
        }
        return new Validation(true, normalized, null);
    }
}
