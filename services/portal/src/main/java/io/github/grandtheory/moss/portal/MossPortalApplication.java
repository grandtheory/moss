package io.github.grandtheory.moss.portal;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Moss 门户/BFF 的唯一入口；一个 JVM 内含 BFF + Control + Host 管理器。 */
@SpringBootApplication(scanBasePackages = "io.github.grandtheory.moss.portal")
@EnableScheduling
public class MossPortalApplication {

    public static void main(String[] args) {
        SpringApplication.run(MossPortalApplication.class, args);
    }
}
