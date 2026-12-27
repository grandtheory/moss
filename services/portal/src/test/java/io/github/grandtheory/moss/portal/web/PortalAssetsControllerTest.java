package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PortalAssetsControllerTest {

    private static final String FINGERPRINT =
            "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:"
                    + "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99";

    @Test
    void noConfigurationMeansNoAssetLinks() {
        assertThat(PortalAssetsController.assetLinksJson(null, List.of())).isEmpty();
        assertThat(PortalAssetsController.assetLinksJson("", List.of(FINGERPRINT))).isEmpty();
        assertThat(PortalAssetsController.assetLinksJson("cn.grandtheory.moss", List.of()))
                .isEmpty();
    }

    @Test
    void validConfigurationProducesAStatement() {
        String json = PortalAssetsController
                .assetLinksJson("cn.grandtheory.moss", List.of(FINGERPRINT))
                .orElseThrow();

        assertThat(json).contains("\"namespace\":\"android_app\"")
                .contains("\"package_name\":\"cn.grandtheory.moss\"")
                .contains("\"sha256_cert_fingerprints\":[\"" + FINGERPRINT + "\"]");
    }

    @Test
    void unconfiguredAssetLinksIs404() throws Exception {
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new PortalAssetsController(null, List.of()))
                .build();
        mockMvc.perform(get("/.well-known/assetlinks.json"))
                .andExpect(status().isNotFound());
    }

    @Test
    void configuredAssetLinksIsJson() throws Exception {
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new PortalAssetsController(
                        "cn.grandtheory.moss", List.of(FINGERPRINT)))
                .build();
        mockMvc.perform(get("/.well-known/assetlinks.json"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "\"package_name\":\"cn.grandtheory.moss\"")));
    }

    @Test
    void multipleFingerprintsAreTrimmedAndKept() {
        String second = FINGERPRINT.replace("AA", "BB");
        String json = PortalAssetsController
                .assetLinksJson("cn.grandtheory.moss", List.of(" " + FINGERPRINT + " ", second))
                .orElseThrow();
        assertThat(json).contains("\"" + FINGERPRINT + "\"")
                .contains("\"" + second + "\"")
                .doesNotContain("\" " + FINGERPRINT);
    }

    @Test
    void assetLinksAnswersBrowserAcceptHeaders() throws Exception {
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new PortalAssetsController(
                        "cn.grandtheory.moss", List.of(FINGERPRINT)))
                .build();
        mockMvc.perform(get("/.well-known/assetlinks.json")
                        .accept(org.springframework.http.MediaType.TEXT_HTML))
                .andExpect(status().isOk());
    }

    @Test
    void invalidPackageNameFailsLoudly() {
        assertThatThrownBy(() -> PortalAssetsController.assetLinksJson("bad package", List.of(FINGERPRINT)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidFingerprintFailsLoudly() {
        assertThatThrownBy(() -> PortalAssetsController.assetLinksJson(
                "cn.grandtheory.moss", List.of("not-a-fingerprint")))
                .isInstanceOf(IllegalStateException.class);
    }
}
