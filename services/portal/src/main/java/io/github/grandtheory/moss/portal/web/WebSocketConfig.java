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
import io.github.grandtheory.moss.portal.node.NodeGatewayHandler;

/** DSH 的 `/api/remote.mux`（服务器 Host）与节点出站 `/node-gateway` 挂在 Portal 根路径下。 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private static final String SERVER_CONTAINER =
            "jakarta.websocket.server.ServerContainer";
    private static final int MESSAGE_BUFFER = 1_048_576;

    private final MossWebSocketHandler handler;
    private final LocalSessionStreamHandler localSessionStreams;
    private final NodeGatewayHandler nodeGateway;
    private final MossPortalProperties properties;

    public WebSocketConfig(
            MossWebSocketHandler handler, LocalSessionStreamHandler localSessionStreams,
            NodeGatewayHandler nodeGateway, MossPortalProperties properties) {
        this.handler = handler;
        this.localSessionStreams = localSessionStreams;
        this.nodeGateway = nodeGateway;
        this.properties = properties;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/remote.mux")
                .addInterceptors(new MossHandshakeInterceptor())
                .setAllowedOrigins(properties.baseUrl());
        registry.addHandler(localSessionStreams, "/portal/api/local-sessions/stream-ws")
                .addInterceptors(new MossHandshakeInterceptor())
                .setAllowedOrigins(properties.baseUrl());
        // 节点网关以配对码/token 鉴权，不使用浏览器 Origin。
        registry.addHandler(nodeGateway, "/node-gateway")
                .setAllowedOriginPatterns("*");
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
