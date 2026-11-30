package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** A4：两个组装根共享 PG 与存储根，第二轮续上同一 Session。 */
class PostgresRestartRecoveryTest extends PostgresTestSupport {

    @TempDir
    Path tempDir;

    @Test
    void secondProcessKeepsPrincipalWorkspaceAndSession() throws Exception {
        String script = fakeDshScript("recall");

        String first = run(
                "--prompt", "记住数字 4242",
                "--dsh-command", script);
        assertThat(first).contains("4242");

        Row firstRow;
        try (var database = open()) {
            firstRow = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT session_id, principal_id, workspace_id FROM sessions
                        WHERE tenant_id = 't_restart' AND status <> 'ENDED'
                        ORDER BY last_active_at DESC LIMIT 1
                        """)) {
                    var rows = statement.executeQuery();
                    assertThat(rows.next()).isTrue();
                    return new Row(rows.getString(1), rows.getString(2), rows.getString(3));
                }
            });
        }

        String second = run(
                "--prompt", "刚才让你记住的数字是多少",
                "--dsh-command", script);
        assertThat(second).contains("4242");

        try (var database = open()) {
            List<Row> sessions = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT session_id, principal_id, workspace_id FROM sessions
                        WHERE tenant_id = 't_restart' AND status <> 'ENDED'
                        """)) {
                    var rows = statement.executeQuery();
                    List<Row> values = new java.util.ArrayList<>();
                    while (rows.next()) {
                        values.add(new Row(rows.getString(1), rows.getString(2), rows.getString(3)));
                    }
                    return values;
                }
            });
            assertThat(sessions).containsExactly(firstRow);
        }
    }

    private record Row(String sessionId, String principalId, String workspaceId) {
    }

    private String run(String... extra) {
        var args = new java.util.ArrayList<>(List.of(
                "--tenant", "t_restart",
                "--account", "acct_restart",
                "--storage-root", tempDir.toString(),
                "--file-isolation", "off",
                "--db-url", POSTGRES.getJdbcUrl(),
                "--db-user", POSTGRES.getUsername(),
                "--db-password", POSTGRES.getPassword()));
        args.addAll(List.of(extra));
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            int code = MossHarness.run(args.toArray(String[]::new));
            assertThat(code).isZero();
        } finally {
            System.setOut(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private String fakeDshScript(String scenario) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path script = tempDir.resolve("fake-dsh-" + scenario + ".sh");
        String classpath = System.getProperty("java.class.path");
        Files.writeString(script, "#!/bin/sh\nexec \"" + java + "\" -cp \"" + classpath
                + "\" " + FakeDshMain.class.getName() + " " + scenario + "\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
        return script.toString();
    }
}
