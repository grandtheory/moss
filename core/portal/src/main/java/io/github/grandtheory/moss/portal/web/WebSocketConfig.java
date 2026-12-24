package io.github.grandtheory.moss.portal.web;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextAttributeEvent;
import jakarta.servlet.ServletContextAttributeListener;
import jakarta.websocket.server.ServerContainer;

import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.node.NodeAwareHandshakeInterceptor;
import io.github.grandtheory.moss.portal.node.NodeEmbedTicketService;
import io.github.grandtheory.moss.portal.node.NodeGatewayHandler;
import io.github.grandtheory.moss.portal.node.NodeOriginResolver;

/** DSH 的 `/api/remote.mux` 与节点 `/node-gateway` 挂在 Portal WebSocket 端点下。 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private static final String SERVER_CONTAINER =
            "jakarta.websocket.server.ServerContainer";
    private static final int MESSAGE_BUFFER = 1_048_576;

    private final MossRemoteMuxHandler handler;
    private final NodeGatewayHandler nodeGateway;
    private final NodeOriginResolver origins;
    private final NodeEmbedTicketService tickets;
    private final MossPortalProperties properties;

    public WebSocketConfig(
            MossRemoteMuxHandler handler, NodeGatewayHandler nodeGateway,
            NodeOriginResolver origins, NodeEmbedTicketService tickets,
            MossPortalProperties properties) {
        this.handler = handler;
        this.nodeGateway = nodeGateway;
        this.origins = origins;
        this.tickets = tickets;
        this.properties = properties;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        String nodePattern = originPattern(properties);
        var mux = registry.addHandler(handler, "/api/remote.mux")
                .addInterceptors(new NodeAwareHandshakeInterceptor(origins, tickets))
                .setAllowedOrigins(properties.baseUrl());
        if (nodePattern != null) {
            mux.setAllowedOriginPatterns(nodePattern);
        }
        // 节点网关握手不信任浏览器 Origin；节点用配对码/令牌鉴权。
        registry.addHandler(nodeGateway, "/node-gateway")
                .setAllowedOriginPatterns("*");
    }

    private static String originPattern(MossPortalProperties properties) {
        String template = properties.nodes().nodeOriginTemplate();
        if (template == null || template.isBlank()) {
            return null;
        }
        java.net.URI base = java.net.URI.create(properties.baseUrl());
        String baseHost = base.getPort() == -1
                ? base.getHost() : base.getHost() + ":" + base.getPort();
        String pattern = template.replace("{nodeKey}", "*").replace("{baseHost}", baseHost);
        // 本地共享 origin 模板可能不含 {nodeKey}；仍允许该模板作为来源。
        return pattern;
    }

    /**
     * 默认 8KB 装不下 DSH 的一帧消息，提到 1MB。
     *
     * <p>Tomcat 在启动过程中才设置 ServerContainer，且晚于 Spring 的 initializer；
     * 这里加属性监听，属性一出现就配置，MockMvc 下没有容器时自然跳过。
     */
    @Bean
    public ServletContextInitializer mossWebSocketLimits() {
        return servletContext -> {
            servletContext.addListener(new ServletContextAttributeListener() {
                @Override
                public void attributeAdded(ServletContextAttributeEvent event) {
                    if (SERVER_CONTAINER.equals(event.getName())) {
                        applyLimits(servletContext);
                    }
                }
            });
            applyLimits(servletContext);
        };
    }

    private static void applyLimits(ServletContext servletContext) {
        Object attribute = servletContext.getAttribute(SERVER_CONTAINER);
        if (attribute instanceof ServerContainer container) {
            container.setDefaultMaxTextMessageBufferSize(MESSAGE_BUFFER);
            container.setDefaultMaxBinaryMessageBufferSize(MESSAGE_BUFFER);
        }
    }
}
