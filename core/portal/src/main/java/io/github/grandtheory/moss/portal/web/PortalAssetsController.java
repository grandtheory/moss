package io.github.grandtheory.moss.portal.web;

import java.time.Duration;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** 根路径被 DSH 占用后，Moss 自己的静态资源仍要显式映射。 */
@Controller
public class PortalAssetsController {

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
