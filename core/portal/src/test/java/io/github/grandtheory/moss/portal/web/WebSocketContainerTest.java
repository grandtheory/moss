package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** 真实 Tomcat 下确认 WS 消息缓冲不是 Boot/Tomcat 默认的 8KB。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "moss.portal.allowed-sub=prn_test",
        "moss.portal.storage.file-isolation=off",
        "moss.portal.storage.root=${java.io.tmpdir}/moss-portal-ws-test",
        "moss.portal.tool-guard.enabled=false"
})
@Import(PortalPagesTest.FakeClient.class)
class WebSocketContainerTest {

    @Autowired
    private ServletContext servletContext;

    @Test
    void raisesMessageBufferLimits() {
        Object attribute = servletContext.getAttribute(
                "jakarta.websocket.server.ServerContainer");
        assertThat(attribute).isInstanceOf(ServerContainer.class);
        ServerContainer container = (ServerContainer) attribute;
        assertThat(container.getDefaultMaxTextMessageBufferSize()).isEqualTo(1_048_576);
        assertThat(container.getDefaultMaxBinaryMessageBufferSize()).isEqualTo(1_048_576);
    }
}
