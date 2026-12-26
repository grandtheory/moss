package io.github.grandtheory.moss.network.service.config;

import io.github.grandtheory.moss.network.service.adapter.gateway.ConnectionHub;
import io.github.grandtheory.moss.network.service.adapter.gateway.GatewayAgentTransport;
import io.github.grandtheory.moss.network.service.adapter.gateway.GatewayHandshakeInterceptor;
import io.github.grandtheory.moss.network.service.adapter.gateway.GatewayOperationCatalog;
import io.github.grandtheory.moss.network.service.adapter.gateway.GatewayWebSocketHandler;
import io.github.grandtheory.moss.network.service.adapter.gateway.HeartbeatMonitor;
import io.github.grandtheory.moss.network.service.adapter.gateway.InMemoryEventStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.AgentNetworkDatabase;
import io.github.grandtheory.moss.network.service.adapter.postgres.AgentNetworkSettings;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcAgentDirectory;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcAuditStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcCommandStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcConnectionStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcCredentialStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcGatewayStore;
import io.github.grandtheory.moss.network.service.adapter.postgres.JdbcRelationStore;
import io.github.grandtheory.moss.network.service.adapter.security.HttpCallerAuthenticator;
import io.github.grandtheory.moss.network.service.application.AuditService;
import io.github.grandtheory.moss.network.service.application.CommandService;
import io.github.grandtheory.moss.network.service.application.ConnectionService;
import io.github.grandtheory.moss.network.service.application.CredentialService;
import io.github.grandtheory.moss.network.service.application.DirectoryService;
import io.github.grandtheory.moss.network.service.application.EventService;
import io.github.grandtheory.moss.network.service.application.GatewayService;
import io.github.grandtheory.moss.network.service.application.TopologyService;
import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.application.port.AgentRelationStore;
import io.github.grandtheory.moss.network.service.application.port.AgentTransport;
import io.github.grandtheory.moss.network.service.application.port.AuditStore;
import io.github.grandtheory.moss.network.service.application.port.CallerAuthenticator;
import io.github.grandtheory.moss.network.service.application.port.CommandStore;
import io.github.grandtheory.moss.network.service.application.port.ConnectionRegistry;
import io.github.grandtheory.moss.network.service.application.port.CredentialStore;
import io.github.grandtheory.moss.network.service.application.port.EventStore;
import io.github.grandtheory.moss.network.service.application.port.GatewayStore;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AgentNetworkProperties.class)
public class NetworkBeans {
    @Bean(destroyMethod = "close")
    public AgentNetworkDatabase agentNetworkDatabase(AgentNetworkProperties properties) {
        String url = properties.getDb().getUrl();
        String username = properties.getDb().getUsername();
        String password = properties.getDb().getPassword();
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("moss.agent-network.db.url (MOSS_AGENT_NETWORK_DB_URL) is required");
        }
        return AgentNetworkDatabase.open(new AgentNetworkSettings(url, username, password));
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public JdbcAgentDirectory jdbcAgentDirectory(AgentNetworkDatabase database) {
        return new JdbcAgentDirectory(database.jdbc());
    }

    @Bean
    public JdbcCredentialStore jdbcCredentialStore(AgentNetworkDatabase database) {
        return new JdbcCredentialStore(database.jdbc());
    }

    @Bean
    public JdbcGatewayStore jdbcGatewayStore(AgentNetworkDatabase database) {
        return new JdbcGatewayStore(database.jdbc());
    }

    @Bean
    public JdbcConnectionStore jdbcConnectionStore(AgentNetworkDatabase database) {
        return new JdbcConnectionStore(database.jdbc(), database.transactions());
    }

    @Bean
    public JdbcCommandStore jdbcCommandStore(AgentNetworkDatabase database) {
        return new JdbcCommandStore(database.jdbc(), database.transactions());
    }

    @Bean
    public JdbcRelationStore jdbcRelationStore(AgentNetworkDatabase database) {
        return new JdbcRelationStore(database.jdbc());
    }

    @Bean
    public JdbcAuditStore jdbcAuditStore(AgentNetworkDatabase database) {
        return new JdbcAuditStore(database.jdbc());
    }

    @Bean
    public AuditService auditService(AuditStore auditStore, Clock clock) {
        return new AuditService(auditStore, clock);
    }

    @Bean
    public DirectoryService directoryService(AgentDirectory directory, AuditService audit, Clock clock) {
        return new DirectoryService(directory, audit, clock);
    }

    @Bean
    public CredentialService credentialService(CredentialStore store, DirectoryService directory,
                                               AuditService audit, Clock clock) {
        return new CredentialService(store, directory, audit, clock);
    }

    @Bean
    public ConnectionHub connectionHub(Clock clock, AgentNetworkProperties properties) {
        return new ConnectionHub(clock, properties.getHeartbeatTimeoutMs());
    }

    @Bean
    public GatewayService gatewayService(GatewayStore store, ConnectionRegistry connections,
                                         AuditService audit, ConnectionHub hub, Clock clock) {
        return new GatewayService(store, connections, audit, hub, clock);
    }

    @Bean
    public ConnectionService connectionService(ConnectionRegistry registry, DirectoryService directory,
                                               GatewayService gateways, AuditService audit,
                                               ConnectionHub hub, Clock clock) {
        return new ConnectionService(registry, directory, gateways, audit, hub, clock);
    }

    @Bean
    public InMemoryEventStore inMemoryEventStore() {
        return new InMemoryEventStore();
    }

    @Bean
    public EventService eventService(EventStore store, Clock clock) {
        return new EventService(store, clock);
    }

    @Bean
    public GatewayOperationCatalog gatewayOperationCatalog(ConnectionHub hub) {
        return new GatewayOperationCatalog(hub);
    }

    @Bean
    public GatewayAgentTransport gatewayAgentTransport(ConnectionHub hub) {
        return new GatewayAgentTransport(hub);
    }

    @Bean
    public CommandService commandService(AgentDirectory directory, CommandStore store, AgentTransport transport,
                                         AuditService audit, AgentNetworkProperties properties, Clock clock) {
        return new CommandService(directory, store, transport, audit, clock,
                Duration.ofMillis(properties.getCommandTimeoutMs()));
    }

    @Bean
    public TopologyService topologyService(DirectoryService directory, AgentRelationStore relations,
                                           ConnectionService connections, AuditService audit, Clock clock) {
        return new TopologyService(directory, relations, connections, audit, clock);
    }

    @Bean
    public GatewayHandshakeInterceptor gatewayHandshakeInterceptor(CredentialService credentials) {
        return new GatewayHandshakeInterceptor(credentials);
    }

    @Bean
    public GatewayWebSocketHandler gatewayWebSocketHandler(ConnectionHub hub, ConnectionService connections,
                                                           CommandService commands, DirectoryService directory,
                                                           CredentialService credentials, EventService events,
                                                           GatewayOperationCatalog operationCatalog,
                                                           AuditService audit, AgentNetworkProperties properties,
                                                           Clock clock) {
        return new GatewayWebSocketHandler(hub, connections, commands, directory, credentials, events,
                operationCatalog, audit, properties.getGatewayId(), properties.getHeartbeatIntervalMs(),
                properties.getHeartbeatTimeoutMs(), clock);
    }

    @Bean
    public HeartbeatMonitor heartbeatMonitor(ConnectionHub hub, ConnectionService connections,
                                             AgentNetworkProperties properties, Clock clock) {
        return new HeartbeatMonitor(hub, connections, properties.getGatewayId(),
                properties.getHeartbeatTimeoutMs(), clock);
    }

    @Bean
    public CallerAuthenticator callerAuthenticator(AgentNetworkProperties properties) {
        return new HttpCallerAuthenticator(properties.isAllowAnonymousCallers(), properties.getCallerTokens());
    }
}
