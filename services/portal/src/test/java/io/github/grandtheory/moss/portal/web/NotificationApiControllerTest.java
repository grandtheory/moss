package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.domain.NotificationDeviceStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

class NotificationApiControllerTest {

    @Test
    void stateReportsSupportedFalseButKeepsDevicesWhenPackageNameIsMissing() {
        NotificationService notifications = mock(NotificationService.class);
        PortalNotificationDelivery delivery = mock(PortalNotificationDelivery.class);
        SessionService sessions = mock(SessionService.class);
        MossPortalProperties properties = new MossPortalProperties(
                "t_default", "Default", null, "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7),
                null, null, null, null,
                new MossPortalProperties.Android("   ", List.of()), null,
                null
            );
        Principal principal = new Principal(
                "p_notify", "t_default", PrincipalKind.HUMAN, null, "Notify",
                32100, PrincipalStatus.ACTIVE);
        PrincipalContext identity = mock(PrincipalContext.class);
        when(identity.principal()).thenReturn(principal);
        MossOidcUser user = mock(MossOidcUser.class);
        when(user.identity()).thenReturn(identity);

        NotificationService.DeviceView device = new NotificationService.DeviceView(
                "dev_1", "Android 手机", NotificationDeviceStatus.CONNECTED,
                Instant.parse("2026-12-16T10:00:00Z"), null,
                Instant.parse("2026-12-16T09:00:00Z"));
        when(notifications.localDevice(principal, null)).thenReturn(Optional.empty());
        when(notifications.listDevices(principal)).thenReturn(List.of(device));

        NotificationApiController controller = new NotificationApiController(
                notifications, delivery, sessions, properties);
        Map<String, Object> state = controller.state(user, null);

        assertThat(state.get("supported")).isEqualTo(false);
        assertThat(state.get("localDevice")).isNull();
        assertThat(state.get("devices")).isEqualTo(List.of(device));
        assertThat(state).doesNotContainKey("latestPairing");
        assertThat((Map<?, ?>) state.get("actions")).isEmpty();
    }
}
