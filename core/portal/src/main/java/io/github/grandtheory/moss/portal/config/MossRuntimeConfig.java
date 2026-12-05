package io.github.grandtheory.moss.portal.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.portal.host.DshHostLauncher;
import io.github.grandtheory.moss.portal.host.HostLauncher;
import io.github.grandtheory.moss.portal.host.HostManager;

/** 打开一次 MossAssembly；portal 与 Control/Host 管理器共用它。 */
@Configuration
@EnableConfigurationProperties(MossPortalProperties.class)
public class MossRuntimeConfig {

    private static final Logger log = LoggerFactory.getLogger(MossRuntimeConfig.class);

    @Bean(destroyMethod = "close")
    public MossAssembly mossAssembly(MossPortalProperties properties) {
        properties.requireAllowedSub();
        MossConfig config = properties.toMossConfig();
        if (config.enforceIsolation()) {
            throw new IllegalStateException(
                    "moss portal: 当前版本未实现 per-Principal UID/DSH_HOME 的 Host 启动；"
                            + "M1 staging 必须显式设置 moss.portal.storage.file-isolation=off，"
                            + "生产隔离由部署单元补齐");
        }
        log.warn("moss portal file isolation is off: Host 与 portal 同 UID，不能宣称隔离");
        if (properties.db().url() == null || properties.db().url().isBlank()) {
            log.warn("moss portal 未配置数据库：portal_events 使用内存存储，重启即丢");
        }
        MossAssembly assembly = MossAssembly.open(config);
        try {
            assembly.server().start();
            return assembly;
        } catch (RuntimeException failure) {
            assembly.close();
            throw failure;
        }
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
