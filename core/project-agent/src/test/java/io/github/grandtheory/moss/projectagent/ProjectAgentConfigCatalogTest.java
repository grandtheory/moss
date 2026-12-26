package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;

/** T1.1 / T2.1 / T2.3 / T3.1 / T8.1 策略矩阵。 */
class ProjectAgentConfigCatalogTest {

    @TempDir
    Path tempDir;

    @Test
    void configIsProfileDrivenAndValidated() {
        ProjectAgentConfig grandtheory = ProjectAgentConfig.parse(args(
                "agent-project-gt", "GrandTheory 项目协作代理：管理 GT 需求。",
                "# GT instructions\n只服务 GT。"), env("gt-token"));
        ProjectAgentConfig moss = ProjectAgentConfig.parse(args(
                "agent-project-moss", "Moss 开发协作代理：管理 Moss 仓库任务。",
                "# Moss instructions\n只服务 Moss。"), env("moss-token"));
        assertThat(grandtheory.description()).isNotEqualTo(moss.description());
        assertThat(grandtheory.instructions()).isNotEqualTo(moss.instructions());
        assertThat(grandtheory.agentId()).isEqualTo("agent-project-gt");
        assertThat(grandtheory.runtimeRef()).startsWith("project-agent:");
        assertThat(grandtheory.sourcePolicy().visibleOperations(null))
                .containsExactlyInAnyOrder("project.list", "project.get",
                        "session.list", "session.get", "todo.list");

        assertThatThrownBy(() -> ProjectAgentConfig.parse(args(
                "a", "desc", "inst"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("凭据");
        assertThatThrownBy(() -> ProjectAgentConfig.parse(args(
                "a", " ", "inst"), env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .message().doesNotContain("secret-token-value");
        assertThatThrownBy(() -> ProjectAgentConfig.parse(args(
                "a", "desc", " "), env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .message().doesNotContain("secret-token-value");
        assertThatThrownBy(() -> ProjectAgentConfig.parse(args(
                "a", "x".repeat(1025), "inst"), env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .message().doesNotContain("secret-token-value");
        assertThatThrownBy(() -> ProjectAgentConfig.parse(args(
                "a", "desc", "x".repeat(33 * 1024)), env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .message().doesNotContain("secret-token-value");
        String[] remote = args("a", "desc", "inst");
        for (int i = 0; i < remote.length; i++) {
            if (remote[i].equals("ws://127.0.0.1:18091/ws/agent-gateway")) {
                remote[i] = "ws://example.com:18091/ws/agent-gateway";
            }
        }
        assertThatThrownBy(() -> ProjectAgentConfig.parse(remote, env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .message().contains("wss");
        String[] queryUrl = args("a", "desc", "inst");
        for (int i = 0; i < queryUrl.length; i++) {
            if (queryUrl[i].equals("ws://127.0.0.1:18091/ws/agent-gateway")) {
                queryUrl[i] = "ws://127.0.0.1:18091/ws/agent-gateway?token=secret";
            }
        }
        assertThatThrownBy(() -> ProjectAgentConfig.parse(queryUrl, env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("userinfo/query/fragment");
        String[] userInfoUrl = args("a", "desc", "inst");
        for (int i = 0; i < userInfoUrl.length; i++) {
            if (userInfoUrl[i].equals("ws://127.0.0.1:18091/ws/agent-gateway")) {
                userInfoUrl[i] = "ws://user:pass@127.0.0.1:18091/ws/agent-gateway";
            }
        }
        assertThatThrownBy(() -> ProjectAgentConfig.parse(userInfoUrl, env("secret-token-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("userinfo/query/fragment");
    }

    @Test
    void tokenFileRequiresProtectedPermissionsAndCliInstructionsWinOverEnvFile() throws Exception {
        Path tokenFile = tempDir.resolve("agent.token");
        Files.writeString(tokenFile, "file-secret-token");
        Files.setPosixFilePermissions(tokenFile,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        List<String> args = new ArrayList<>(List.of(args("agent-file", "desc", "cli instructions")));
        args.add("--agent-token-file");
        args.add(tokenFile.toString());
        ProjectAgentConfig ok = ProjectAgentConfig.parse(args.toArray(String[]::new), Map.of());
        assertThat(ok.agentToken()).isEqualTo("file-secret-token");

        Path instructionsFile = tempDir.resolve("env-instructions.md");
        Files.writeString(instructionsFile, "env file instructions");
        ProjectAgentConfig cliWins = ProjectAgentConfig.parse(
                args.toArray(String[]::new),
                Map.of("MOSS_PROJECT_AGENT_INSTRUCTIONS_FILE", instructionsFile.toString()));
        assertThat(cliWins.instructions()).isEqualTo("cli instructions");

        Files.setPosixFilePermissions(tokenFile,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
        assertThatThrownBy(() -> ProjectAgentConfig.parse(args.toArray(String[]::new), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("600");
    }

    @Test
    void catalogFiltersByTopLevelSourceRefOnly() {
        SourceRefPolicy policy = SourceRefPolicy.parse(
                "main-agent:alice", null, ProjectOperationCatalog.names());
        CatalogResponder responder = new CatalogResponder(policy, () -> true);

        Map<String, Object> allowed = responder.respond(catalogRequest("main-agent:alice"));
        assertThat(operations(allowed)).hasSize(14);
        assertThat(operations(allowed).stream().map(op -> op.get("name")).toList())
                .containsExactlyElementsOf(ProjectOperationCatalog.ORDER);
        assertThat(allowed).containsEntry("requestId", "catalog-1")
                .containsEntry("connectionId", "conn-1").containsEntry("epoch", 3L);

        for (Object sourceRef : new Object[]{null, "", "other", "MAIN-AGENT:ALICE",
                " main-agent:alice"}) {
            Map<String, Object> request = catalogRequest(sourceRef);
            request.put("headers", Map.of("sourceRef", "main-agent:alice"));
            request.put("args", Map.of("sourceRef", "main-agent:alice"));
            Map<String, Object> response = responder.respond(request);
            assertThat(operations(response).stream().map(op -> op.get("name")).toList())
                    .containsExactlyInAnyOrder("project.list", "project.get",
                            "session.list", "session.get", "todo.list");
        }

        CatalogResponder wildcard = new CatalogResponder(
                SourceRefPolicy.parse("*", null, ProjectOperationCatalog.names()), () -> true);
        assertThat(operations(wildcard.respond(catalogRequest("anonymous")))).hasSize(14);

        CatalogResponder empty = new CatalogResponder(
                SourceRefPolicy.parse("", "", ProjectOperationCatalog.names()), () -> true);
        assertThat(operations(empty.respond(catalogRequest("main-agent:alice")))).isEmpty();

        CatalogResponder unavailable = new CatalogResponder(policy, () -> false);
        Map<String, Object> error = unavailable.respond(catalogRequest("main-agent:alice"));
        assertThat(error).doesNotContainKey("operations");
        assertThat(error.get("error")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> errorMap = (Map<String, Object>) error.get("error");
        assertThat(errorMap).containsEntry("code", "E_UNAVAILABLE");
        assertThat(String.valueOf(errorMap.get("message"))).isNotBlank();
        assertThatThrownBy(() -> SourceRefPolicy.parse(null, "project.list,nope",
                ProjectOperationCatalog.names()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void catalogHasCompleteConsistentFourteenDescriptors() {
        List<ProjectOperationCatalog.Descriptor> descriptors =
                ProjectOperationCatalog.descriptors();
        assertThat(descriptors).hasSize(14);
        assertThat(descriptors.stream().map(ProjectOperationCatalog.Descriptor::name).toList())
                .containsExactlyElementsOf(ProjectOperationCatalog.ORDER);
        for (ProjectOperationCatalog.Descriptor descriptor : descriptors) {
            assertThat(descriptor.version()).isEqualTo("v1");
            assertThat(descriptor.description()).isNotBlank();
            assertThat(descriptor.sideEffect()).isIn("READ", "WRITE", "EXECUTE");
            assertThat(descriptor.requiredActions()).isNotEmpty();
            assertThat(descriptor.timeoutMs()).isPositive();
            assertThat(descriptor.errors()).isNotEmpty();
            assertThat(descriptor.examples()).isNotEmpty();
            for (String example : descriptor.examples()) {
                assertThat(JsonSupport.parseObject(example)).isNotNull();
            }
            assertThat(descriptor.metadata()).containsKey("domain")
                    .containsKey("async");
            assertThat(descriptor.metadata().get("domain"))
                    .isEqualTo(descriptor.name().substring(0, descriptor.name().indexOf('.')));
            boolean async = descriptor.name().equals("session.message.append")
                    || descriptor.name().equals("session.cancel");
            assertThat(descriptor.metadata().get("async")).isEqualTo(async);
            assertSchema(descriptor.inputSchema());
            assertSchema(descriptor.outputSchema());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> markReadProps = (Map<String, Object>) ProjectOperationCatalog
                .find("session.markRead").orElseThrow().inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> upToSchema = (Map<String, Object>) markReadProps.get("upToSequence");
        assertThat(upToSchema.get("type")).isEqualTo(List.of("integer", "null"));
        assertThat(ProjectOperationCatalog.find("session.message.append"))
                .get().satisfies(descriptor -> {
                    assertThat(descriptor.sideEffect()).isEqualTo("EXECUTE");
                    assertThat(descriptor.idempotent()).isTrue();
                    assertThat(descriptor.timeoutMs()).isEqualTo(15000L);
                    assertThat(descriptor.errors()).contains("E_SESSION_BUSY",
                            "E_SESSION_ENDED", "E_PROJECT_ARCHIVED", "E_CONFLICT");
                });
        assertThat(ProjectOperationCatalog.find("todo.update")).get()
                .satisfies(descriptor -> {
                    assertThat(descriptor.idempotent()).isFalse();
                    assertThat(descriptor.errors()).contains("E_TODO_NOT_FOUND",
                            "E_TODO_NOT_OPEN");
                });
    }

    @SuppressWarnings("unchecked")
    private static void assertSchema(Map<String, Object> schema) {
        assertThat(schema).containsEntry("type", "object");
        assertThat(schema.get("properties")).isInstanceOf(Map.class);
        assertThat(schema).containsEntry("additionalProperties", false);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> operations(Map<String, Object> response) {
        return (List<Map<String, Object>>) response.get("operations");
    }

    private static Map<String, Object> catalogRequest(Object sourceRef) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("v", 1);
        request.put("type", "catalog.request");
        request.put("requestId", "catalog-1");
        request.put("connectionId", "conn-1");
        request.put("epoch", 3L);
        if (sourceRef != null) {
            request.put("sourceRef", sourceRef);
        }
        return request;
    }

    private String[] args(String agentId, String description, String instructions) {
        List<String> args = new ArrayList<>();
        args.addAll(List.of(
                "--tenant", "t_default", "--account", "alice",
                "--tenant-name", "Default", "--account-provider", "cli",
                "--storage-root", tempDir.toString(), "--file-isolation", "off",
                "--agent-id", agentId,
                "--agent-network-ws-url", "ws://127.0.0.1:18091/ws/agent-gateway",
                "--agent-description", description,
                "--agent-instructions", instructions));
        return args.toArray(String[]::new);
    }

    private static Map<String, String> env(String token) {
        return Map.of("MOSS_PROJECT_AGENT_TOKEN", token);
    }
}
