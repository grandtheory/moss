package io.github.grandtheory.moss.portal.web;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 根路径被 DSH 占用后，Moss 自己的静态资源仍要显式映射。 */
@Controller
public class PortalAssetsController {

    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    private static final Pattern SHA256_FINGERPRINT =
            Pattern.compile("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){31}");

    private final String packageName;
    private final List<String> fingerprints;

    @org.springframework.beans.factory.annotation.Autowired
    public PortalAssetsController(MossPortalProperties properties) {
        this(properties.android().packageName(), properties.android().sha256Fingerprints());
    }

    PortalAssetsController(String packageName, List<String> fingerprints) {
        this.packageName = packageName;
        this.fingerprints = fingerprints == null ? List.of() : List.copyOf(fingerprints);
    }

    @GetMapping(value = "/portal.css", produces = "text/css")
    public ResponseEntity<Resource> portalCss() {
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("text/css"))
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(new ClassPathResource("static/portal.css"));
    }

    @GetMapping("/favicon.ico")
    public ResponseEntity<Void> favicon() {
        return ResponseEntity.noContent().build();
    }

    /**
     * TWA 的 Digital Asset Links。未配置（公开仓默认）时返回 404，
     * 避免输出空 statement 让 Chrome 校验失败却难排查。
     */
    @GetMapping("/.well-known/assetlinks.json")
    public ResponseEntity<String> assetLinks() {
        return assetLinksJson(packageName, fingerprints)
                .map(body -> ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                        .body(body))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    static Optional<String> assetLinksJson(String packageName, List<String> fingerprints) {
        if (packageName == null || packageName.isBlank()
                || fingerprints == null || fingerprints.isEmpty()) {
            return Optional.empty();
        }
        if (!PACKAGE_NAME.matcher(packageName).matches()) {
            throw new IllegalStateException("moss.portal.android.package-name 不是合法包名");
        }
        for (String fingerprint : fingerprints) {
            String trimmed = fingerprint == null ? null : fingerprint.trim();
            if (trimmed == null || !SHA256_FINGERPRINT.matcher(trimmed).matches()) {
                throw new IllegalStateException(
                        "moss.portal.android.sha256-fingerprints 含非法 SHA-256 指纹");
            }
        }
        String quoted = String.join(",",
                fingerprints.stream()
                        .map(value -> "\"" + value.trim() + "\"")
                        .toList());
        return Optional.of("[{\"relation\":[\"delegate_permission/common.handle_all_urls\"],"
                + "\"target\":{\"namespace\":\"android_app\","
                + "\"package_name\":\"" + packageName + "\","
                + "\"sha256_cert_fingerprints\":[" + quoted + "]}}]");
    }

    @GetMapping(value = "/manifest.webmanifest", produces = "application/manifest+json")
    public ResponseEntity<Resource> manifest() {
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("application/manifest+json"))
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(new ClassPathResource("static/manifest.webmanifest"));
    }

    @GetMapping(value = "/icons/icon-192.png", produces = "image/png")
    public ResponseEntity<Resource> icon192() {
        return icon("static/icons/icon-192.png");
    }

    @GetMapping(value = "/icons/icon-512.png", produces = "image/png")
    public ResponseEntity<Resource> icon512() {
        return icon("static/icons/icon-512.png");
    }

    @GetMapping(value = "/icons/icon-512-staging.png", produces = "image/png")
    public ResponseEntity<Resource> icon512Staging() {
        return icon("static/icons/icon-512-staging.png");
    }

    @GetMapping(value = "/icons/apple-touch-icon.png", produces = "image/png")
    public ResponseEntity<Resource> appleTouchIcon() {
        return icon("static/icons/apple-touch-icon.png");
    }

    @GetMapping(value = "/icons/moss-icon.svg", produces = "image/svg+xml")
    public ResponseEntity<Resource> mossIconSvg() {
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("image/svg+xml"))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(new ClassPathResource("static/icons/moss-icon.svg"));
    }

    private static ResponseEntity<Resource> icon(String path) {
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(new ClassPathResource(path));
    }
}
