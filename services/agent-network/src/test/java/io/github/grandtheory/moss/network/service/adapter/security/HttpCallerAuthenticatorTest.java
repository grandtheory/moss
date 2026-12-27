package io.github.grandtheory.moss.network.service.adapter.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HttpCallerAuthenticatorTest {
    @Test
    void mapsValidTokenToOpaqueSourceRef() {
        HttpCallerAuthenticator auth = new HttpCallerAuthenticator(false, Map.of("token-a", "caller-a"));
        assertThat(auth.authenticate("Bearer token-a", null)).isEqualTo("caller-a");
    }

    @Test
    void rejectsMissingTokenUnlessAnonymousExplicitlyEnabled() {
        HttpCallerAuthenticator auth = new HttpCallerAuthenticator(false, Map.of("token-a", "caller-a"));
        assertThatThrownBy(() -> auth.authenticate(null, "self-reported"))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.UNAUTHORIZED);
    }

    @Test
    void anonymousGetsOnlyReservedSourceRef() {
        HttpCallerAuthenticator auth = new HttpCallerAuthenticator(true, Map.of());
        assertThat(auth.authenticate(null, "self-reported")).isEqualTo("anonymous");
    }

    @Test
    void invalidTokenNeverDowngradesToAnonymous() {
        HttpCallerAuthenticator auth = new HttpCallerAuthenticator(true, Map.of("token-a", "caller-a"));
        assertThatThrownBy(() -> auth.authenticate("Bearer wrong", null))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.UNAUTHORIZED);
    }
}
