package io.github.grandtheory.moss.portal.node;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/**
 * 按节点 origin 模板解析 Host：节点子域或本地固定节点 origin。
 * 返回节点 origin 标记；共享本地 origin 场景 nodeId 为 null，由视图 cookie 决定。
 */
@Component
public class NodeOriginResolver {

    public record Origin(boolean nodeOrigin, String nodeIdOrNull) {
        public static final Origin PARENT = new Origin(false, null);
    }

    private final MossPortalProperties properties;
    private final Pattern hostPattern;
    private final boolean hasNodeKey;
    private final int groupCount;

    public NodeOriginResolver(MossPortalProperties properties) {
        this.properties = properties;
        String templateHost = hostPart(properties.nodes().nodeOriginTemplate());
        String baseHost = authority(properties.baseUrl());
        String expanded = templateHost.replace("{baseHost}", baseHost);
        this.hasNodeKey = expanded.contains("{nodeKey}");
        String[] segments = expanded.split("\\{nodeKey\\}", -1);
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                regex.append("([a-z0-9-]+)");
            }
            regex.append(Pattern.quote(segments[i]));
        }
        regex.append("$");
        this.hostPattern = Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
        this.groupCount = segments.length - 1;
    }

    public String originFor(String nodeId) {
        String template = properties.nodes().nodeOriginTemplate();
        String nodeKey = nodeKey(nodeId);
        return template.replace("{nodeKey}", nodeKey)
                .replace("{baseHost}", authority(properties.baseUrl()));
    }

    public Origin resolveHost(String host) {
        if (host == null || host.isBlank()) {
            return Origin.PARENT;
        }
        Matcher matcher = hostPattern.matcher(host);
        if (!matcher.matches()) {
            return Origin.PARENT;
        }
        if (!hasNodeKey || groupCount == 0) {
            return new Origin(true, null);
        }
        return new Origin(true, matcher.group(1));
    }

    public static String nodeKey(String nodeId) {
        return nodeId == null ? "" : nodeId.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]", "");
    }

    private static String hostPart(String template) {
        String rest = template;
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
        }
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            rest = rest.substring(0, slash);
        }
        return rest;
    }

    private static String authority(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost() == null ? baseUrl : uri.getHost();
        return uri.getPort() == -1 ? host : host + ":" + uri.getPort();
    }
}
