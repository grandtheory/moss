package io.github.grandtheory.moss.portal.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;

/** T1/T2：host.idle 的默认值、环境变量覆盖，以及和 portal JVM 内 assembly 的同一事实。 */
class MossPortalPropertiesTest {

    @Test
    void defaultsModelSelectionToMossAuto() throws IOException {
        MossPortalProperties properties = bind(Map.of());

        assertThat(properties.dsh().provider()).isEqualTo("moss");
        assertThat(properties.dsh().model()).isEqualTo("auto");
        assertThat(properties.toMossConfig().dsh().provider()).isEqualTo("moss");
        assertThat(properties.toMossConfig().dsh().model()).isEqualTo("auto");
    }

    @Test
    void providerOnlyOverrideDerivesModelAndKeyEnv() throws IOException {
        MossPortalProperties deepseek = bind(Map.of("MOSS_PROVIDER", "deepseek"));
        assertThat(deepseek.dsh().provider()).isEqualTo("deepseek");
        assertThat(deepseek.dsh().model()).isEqualTo("deepseek-flash");
        assertThat(deepseek.dsh().apiKeyEnv()).isEqualTo("DEEPSEEK_API_KEY");

        MossPortalProperties xiaomi = bind(Map.of("MOSS_PROVIDER", "xiaomi"));
        assertThat(xiaomi.dsh().model()).isEqualTo("mimo-v2.6-flash");
        assertThat(xiaomi.dsh().apiKeyEnv()).isEqualTo("XIAOMI_API_KEY");
    }

    @Test
    void applicationYamlDefaultsHostIdleToEightHours() throws IOException {
        MossPortalProperties properties = bind(Map.of());

        assertThat(properties.host().idle()).isEqualTo(Duration.ofHours(8));
    }

    @Test
    void environmentCanOverrideHostIdle() throws IOException {
        MossPortalProperties properties = bind(Map.of("MOSS_PORTAL_HOST_IDLE", "2h"));

        assertThat(properties.host().idle()).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void hostIdleIsSharedWithThePortalAssemblyReaper() throws IOException {
        MossPortalProperties properties = bind(Map.of());

        assertThat(properties.toMossConfig().idleTimeout())
                .isEqualTo(properties.host().idle());
    }

    @Test
    void hostIdleFallsBackToEightHoursWhenConstructedDirectly() {
        MossPortalProperties.Host host = new MossPortalProperties.Host(
                null, null, null, null, null, null, 0, null, null, null, null, 5, 2);

        assertThat(host.idle()).isEqualTo(Duration.ofHours(8));
    }

    @Test
    void binderDefaultIsEightHoursWhenIdleIsAbsent() {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource(
                "test", Map.of("moss.portal.host.bind", "127.0.0.1")));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));
        MossPortalProperties.Host host = binder
                .bind("moss.portal.host", MossPortalProperties.Host.class)
                .get();

        assertThat(host.idle()).isEqualTo(Duration.ofHours(8));
    }

    private static MossPortalProperties bind(Map<String, Object> overrides) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        Map<String, Object> system = new HashMap<>();
        system.put("user.home", System.getProperty("user.home"));
        system.put("user.dir", System.getProperty("user.dir"));
        sources.addLast(new MapPropertySource("system", system));
        new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        if (!overrides.isEmpty()) {
            sources.addFirst(new MapPropertySource("test", overrides));
        }
        Binder binder = new Binder(
                ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
        return binder.bind("moss.portal", MossPortalProperties.class).get();
    }
}
