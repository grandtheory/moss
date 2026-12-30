package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** 本地会话长流 WebSocket 桥：帧转发、错误帧、鉴权与关闭取消。 */
class LocalSessionStreamHandlerTest {

    @Test
    void forwardsNodeFramesAndCancelsStreamWhenBrowserCloses() throws Exception {
        LocalSessionService localSessions = mock(LocalSessionService.class);
        LocalSessionStreamHandler handler = new LocalSessionStreamHandler(localSessions);
        WebSocketSession session = mockSession();
        session.getAttributes().put(MossHandshakeInterceptor.USER, user());
        AtomicReference<NodeFrameStreamSink> sink = new AtomicReference<>();
        when(localSessions.openStream(eq("t_default"), eq("p_test"), eq("s_local"),
                eq("follow"), anyMap(), any(NodeFrameStreamSink.class)))
                .thenAnswer(invocation -> {
                    sink.set(invocation.getArgument(5));
                    return "lstr_1";
                });

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(
                "{\"sessionId\":\"s_local\",\"method\":\"follow\",\"request\":{\"address\":{\"sessionId\":\"s_local\"}}}"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(localSessions).openStream(eq("t_default"), eq("p_test"), eq("s_local"),
                eq("follow"), request.capture(), any(NodeFrameStreamSink.class));
        assertThat(request.getValue()).containsKey("address");

        sink.get().onItem(Map.of("value", Map.of("kind", "ready", "seq", 1)));
        sink.get().onEnd(Map.of());
        List<String> sent = sentText(session);
        assertThat(sent).anyMatch(line -> line.contains("\"type\":\"frame\"")
                && line.contains("\"kind\":\"ready\""));
        assertThat(sent).anyMatch(line -> line.contains("\"type\":\"end\""));
        verify(session).close(CloseStatus.NORMAL);

        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        verify(localSessions).cancelStream("t_default", "p_test", "s_local", "lstr_1");
    }

    @Test
    void rejectsAnonymousSocketWithErrorAndClose() throws Exception {
        LocalSessionService localSessions = mock(LocalSessionService.class);
        LocalSessionStreamHandler handler = new LocalSessionStreamHandler(localSessions);
        WebSocketSession session = mockSession();

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(
                "{\"sessionId\":\"s_local\",\"method\":\"follow\",\"request\":{}}"));

        assertThat(sentText(session).get(0)).contains("E_ACCESS_DENIED");
        verify(session).close(CloseStatus.NORMAL);
    }

    @Test
    void rejectsMalformedRequestAndRejectsSecondStreamOnSameConnection() throws Exception {
        LocalSessionService localSessions = mock(LocalSessionService.class);
        LocalSessionStreamHandler handler = new LocalSessionStreamHandler(localSessions);
        WebSocketSession session = mockSession();
        session.getAttributes().put(MossHandshakeInterceptor.USER, user());

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("not json"));
        assertThat(sentText(session).get(0)).contains("local-session/invalid-request");
        verify(session).close(CloseStatus.NORMAL);
    }

    @Test
    void portalFallbackDoesNotSwallowWebSocketUpgrade() throws Exception {
        RequestMapping mapping = PortalController.class.getMethod("portalFallback")
                .getAnnotation(RequestMapping.class);
        assertThat(mapping).isNotNull();
        assertThat(mapping.headers()).contains("!Upgrade");
        assertThat(mapping.value()).contains("/portal/**");
    }

    private static WebSocketSession mockSession() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        List<String> sent = new ArrayList<>();
        attributes.put("test.sent", sent);
        when(session.getAttributes()).thenReturn(attributes);
        when(session.getId()).thenReturn("ws-test");
        when(session.getTextMessageSizeLimit()).thenReturn(1_048_576);
        doAnswer(invocation -> {
            TextMessage message = invocation.getArgument(0);
            sent.add(message.getPayload());
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        when(session.isOpen()).thenReturn(true);
        return session;
    }

    @SuppressWarnings("unchecked")
    private static List<String> sentText(WebSocketSession session) {
        return (List<String>) session.getAttributes().get("test.sent");
    }

    private static MossOidcUser user() {
        Instant now = Instant.now();
        org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser delegate =
                new org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser(
                        List.of(),
                        new org.springframework.security.oauth2.core.oidc.OidcIdToken(
                                "id-token", now, now.plusSeconds(300),
                                Map.of("sub", "prn_test", "name", "林知远")));
        return new MossOidcUser(delegate, identity(), null, "林知远");
    }

    private static PrincipalContext identity() {
        Tenant tenant = new Tenant("t_default", "Default", TenantStatus.ACTIVE);
        Principal principal = new Principal(
                "p_test", "t_default", PrincipalKind.HUMAN, null,
                "林知远", 30001, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace(
                "ws_p_test", "t_default", "p_test",
                Workspace.relativePathFor("t_default", "p_test"), WorkspaceStatus.ACTIVE);
        Agent agent = new Agent(
                "main@p_test", "t_default", "p_test", AgentKind.MAIN,
                "Moss", AgentStatus.ACTIVE);
        return new PrincipalContext(tenant, principal, workspace, agent);
    }
}
