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

/** DSH 的 `/api/remote.mux` 直接挂在 Moss 根路径下。 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private static final String SERVER_CONTAINER =
            "jakarta.websocket.server.ServerContainer";
    private static final int MESSAGE_BUFFER = 1_048_576;

    private final MossWebSocketHandler handler;
    private final MossPortalProperties properties;

    public WebSocketConfig(
            MossWebSocketHandler handler, MossPortalProperties properties) {
        this.handler = handler;
        this.properties = properties;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/remote.mux")
                .addInterceptors(new MossHandshakeInterceptor())
                .setAllowedOrigins(properties.baseUrl());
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
