package io.github.grandtheory.moss.portal.web;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostState;
import io.github.grandtheory.moss.portal.host.HostStatus;

/** 没有 moss.portal.android.* 配置时，公开端点必须是 404，而不是空 statement。 */
@SpringBootTest(properties = {
        "moss.portal.allowed-sub=prn_test",
        "moss.portal.storage.file-isolation=off",
        "moss.portal.storage.root=${java.io.tmpdir}/moss-portal-assetlinks-test",
        "moss.portal.tool-guard.enabled=false"
})
@AutoConfigureMockMvc
@Import(PortalPagesTest.FakeClient.class)
class PortalAssetsUnconfiguredTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private HostManager hosts;

    @BeforeEach
    void hostStatusDefaultsToNew() {
        when(hosts.status(anyString())).thenReturn(HostStatus.of(HostState.NEW));
    }

    @Test
    void assetLinksIs404WhenNotConfigured() throws Exception {
        mockMvc.perform(get("/.well-known/assetlinks.json"))
                .andExpect(status().isNotFound());
    }
}
