package io.github.grandtheory.moss.portal.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.portal.host.DshHostLauncher;
import io.github.grandtheory.moss.portal.host.HostLauncher;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.web.PortalNotificationDelivery;

/** 打开一次 MossAssembly；portal 与 Control/Host 管理器共用它。 */
@Configuration
@EnableConfigurationProperties(MossPortalProperties.class)
public class MossRuntimeConfig {

    private static final Logger log = LoggerFactory.getLogger(MossRuntimeConfig.class);

    @Bean(destroyMethod = "close")
    public MossAssembly mossAssembly(MossPortalProperties properties,
                                     PortalNotificationDelivery delivery) {
        MossConfig config = properties.toMossConfig();
        if (properties.singlePrincipalOnly()) {
            log.warn("moss portal admission is narrowed to allowed-sub={}",
                    properties.allowedSub());
        } else {
            log.info("moss portal admission is open to Grand Theory principals holding the "
                    + "'{}' role", properties.requiredRole());
        }
        MossIsolation.requireReady(config, properties.host().profile());
        if (config.enforceIsolation()) {
            log.info("moss portal file isolation is required: each Host runs as its Principal UID");
        } else {
            log.warn("moss portal file isolation is off: Host 与 portal 同 UID，不能宣称隔离");
        }
        if (properties.db().url() == null || properties.db().url().isBlank()) {
            log.warn("moss portal 未配置数据库：portal_events 使用内存存储，重启即丢");
        }
        MossAssembly assembly = MossAssembly.open(config, delivery);
        try {
            assembly.server().start();
            return assembly;
        } catch (RuntimeException failure) {
            assembly.close();
            throw failure;
        }
    }

    @Bean
    public NotificationService notificationService(MossAssembly assembly) {
        return assembly.notificationService();
    }

    @Bean
    public SessionService portalSessionService(MossAssembly assembly) {
        return assembly.sessionService();
    }

    @Bean
    public NodeRegistryService nodeRegistryService(MossAssembly assembly) {
        return assembly.nodeRegistryService();
    }

    @Bean
    public NodePreferenceService nodePreferenceService(MossAssembly assembly) {
        return assembly.nodePreferenceService();
    }

    @Bean
    public ConfirmationService confirmationService(MossAssembly assembly) {
        return assembly.confirmationService();
    }

    @Bean
    public LocalFileService localFileService(MossAssembly assembly) {
        return assembly.localFileService();
    }

    @Bean
    public LocalSessionService localSessionService(MossAssembly assembly) {
        return assembly.localSessionService();
    }

    @Bean
    public HostLauncher hostLauncher(
            MossAssembly assembly, MossPortalProperties properties) {
        return new DshHostLauncher(assembly, properties);
    }

    @Bean
    public HostManager hostManager(
            HostLauncher launcher,
            MossPortalProperties properties,
            MossAssembly assembly) {
        return new HostManager(launcher, properties, assembly.portalAudit());
    }
}
