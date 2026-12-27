package io.github.grandtheory.moss.portal.localagent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/** 本地 Agent 组件装配：配置缺失/非法时外部客户端不抛错，调用时 fail-closed 禁用。 */
@Configuration
@EnableConfigurationProperties(LocalAgentProperties.class)
public class LocalAgentRuntimeConfig {

    private static final Logger log = LoggerFactory.getLogger(LocalAgentRuntimeConfig.class);

    public LocalAgentRuntimeConfig(LocalAgentProperties properties) {
        if (properties.enabled() && !properties.usable()) {
            log.warn("moss local agent disabled: {}", properties.disabledReason());
        }
    }

    @Bean
    public LocalAgentAdminClient localAgentAdminClient(LocalAgentProperties properties) {
        return new LocalAgentAdminClient(properties);
    }

    @Bean
    public LocalAgentCaller localAgentCaller(LocalAgentProperties properties) {
        return new SdkLocalAgentCaller(properties);
    }

    @Bean
    public MainAgentNodeFactory mainAgentNodeFactory(LocalAgentProperties properties) {
        return new SdkMainAgentNodeFactory(properties);
    }

    @Bean(destroyMethod = "close")
    public MainAgentNodeManager mainAgentNodeManager(
            LocalAgentProperties properties,
            LocalAgentAdminClient admin,
            LocalAgentCaller caller,
            MainAgentNodeFactory nodeFactory) {
        return new MainAgentNodeManager(properties, admin, caller, nodeFactory);
    }

    @Bean
    public LocalAgentAudit localAgentAudit(MossAssembly assembly) {
        return new LocalAgentAudit(assembly.portalAudit());
    }

    @Bean
    public LocalAgentAuthorizer localAgentAuthorizer(
            LocalAgentProperties properties, LocalAgentCaller caller, LocalAgentAudit audit,
            MainAgentNodeManager nodeManager) {
        return new LocalAgentAuthorizer(properties, caller, audit, nodeManager);
    }

    @Bean
    public ReadOnlyOperationService readOnlyOperationService(
            LocalAgentProperties properties,
            LocalAgentAuthorizer authorizer,
            MainAgentNodeManager nodeManager,
            LocalAgentAudit audit) {
        return new ReadOnlyOperationService(properties, authorizer, nodeManager, audit);
    }

    @Bean
    public LocalAgentService localAgentService(
            LocalAgentProperties properties,
            LocalAgentAuthorizer authorizer,
            ReadOnlyOperationService operations,
            LocalAgentCaller caller) {
        return new LocalAgentService(properties, authorizer, operations, caller);
    }

    @Bean(destroyMethod = "close")
    public LocalAgentSseService localAgentSseService(
            LocalAgentProperties properties,
            LocalAgentAuthorizer authorizer,
            LocalAgentCaller caller,
            LocalAgentAudit audit) {
        return new LocalAgentSseService(properties, authorizer, caller, audit);
    }
}
