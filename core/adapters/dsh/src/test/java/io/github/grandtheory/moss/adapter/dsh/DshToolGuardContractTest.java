package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 真实 DSH 的脚本化契约测试：不用模型，只让一个测试插件在 DSH 进程内调用
 * {@code ctx.waterfall('tools/execute', ...)}，验证插件确实被 patch 加载、listener
 * 被 DSH 派发，并且 allow/deny 两个方向都经过 Moss。
 *
 * <p>需要本机 DSH profile 与 npx；默认跳过，设置 {@code MOSS_REAL_DSH=1} 才执行。
 * 这是真实 DSH 的快速契约，不替代模型驱动的 T10。
 */
class DshToolGuardContractTest {

    private static final String VERSION = "0.2.3-alpha.2";

    @TempDir
    Path tempDir;

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void realDshLoadsPluginAndDispatchesAllowAndDeny() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("MOSS_REAL_DSH")),
                "set MOSS_REAL_DSH=1 to run the real DSH contract test");
        Path dshHome = dshHome();
        Assumptions.assumeTrue(Files.isDirectory(dshHome.resolve("profiles").resolve("moss-poc")),
                "DSH moss-poc profile is not installed: " + dshHome);
        Assumptions.assumeTrue(commandExists("npx"), "npx is not available");

        Path plugin = DshToolGuardPlugin.install(tempDir.resolve("dsh-base").toAbsolutePath());
        Path testPlugin = tempDir.resolve("moss-tool-guard-contract.mjs");
        Files.writeString(testPlugin, testPluginSource(), StandardCharsets.UTF_8);
        Path patch = tempDir.resolve("contract.patch.yml");
        Files.writeString(patch, "- insert:\n"
                + "    - id: moss-tool-guard\n"
                + "      name: '" + escape(plugin) + "'\n"
                + "    - id: moss-tool-guard-contract\n"
                + "      name: '" + escape(testPlugin) + "'\n", StandardCharsets.UTF_8);

        AtomicInteger authorizes = new AtomicInteger();
        AtomicInteger dispatches = new AtomicInteger();
        startGuard(authorizes, dispatches);

        ProcessBuilder builder = new ProcessBuilder(
                "npx", "-y", "@deepseek-ai/dsh@" + VERSION,
                "--profile", "headless", "--patch", patch.toString());
        builder.redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        environment.put("DSH_HOME", dshHome.toString());
        environment.put("MOSS_TOOL_GUARD_URL", "http://127.0.0.1:" + port());
        environment.put("MOSS_TOOL_GUARD_TOKEN", "tok_contract");
        environment.put("MOSS_TOOL_GUARD_SESSION_ID", "s_contract");
        environment.put("MOSS_TOOL_GUARD_TIMEOUT_MS", "3000");
        environment.put("XIAOMI_API_KEY", "dummy");

        Process process = builder.start();
        boolean exited = process.waitFor(Duration.ofSeconds(45).toMillis(), TimeUnit.MILLISECONDS);
        if (!exited) {
            process.destroyForcibly();
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(exited).as("DSH did not exit; output:%n%s", output).isTrue();
        assertThat(output).contains("CONTRACT_ALLOW");
        assertThat(output).contains("CONTRACT_DENY E_TOOL_NOT_GRANTED");
        assertThat(authorizes.get()).isGreaterThanOrEqualTo(2);
        assertThat(dispatches.get()).isGreaterThanOrEqualTo(1);
    }

    private void startGuard(AtomicInteger authorizes, AtomicInteger dispatches) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/moss/tools/authorize", exchange -> {
            authorizes.incrementAndGet();
            String body = read(exchange);
            String response = body.contains("\"bash\"")
                    ? "{\"decision\":\"deny\",\"reason\":\"E_TOOL_NOT_GRANTED\"}"
                    : "{\"decision\":\"allow\",\"authorizationId\":\"ta_contract\"}";
            write(exchange, response);
        });
        server.createContext("/moss/tools/dispatched", exchange -> {
            dispatches.incrementAndGet();
            read(exchange);
            write(exchange, "{\"dispatched\":true}");
        });
        server.start();
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private static String read(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void write(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Path dshHome() {
        String configured = System.getenv("DSH_HOME");
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".config", "moss", "dsh-poc")
                : Path.of(configured);
    }

    private static boolean commandExists(String command) {
        try {
            Process process = new ProcessBuilder("sh", "-c", "command -v " + command)
                    .redirectErrorStream(true).start();
            return process.waitFor() == 0;
        } catch (IOException | InterruptedException failure) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String escape(Path path) {
        return path.toAbsolutePath().normalize().toString().replace("'", "''");
    }

    private static String testPluginSource() {
        return """
                export const name = 'moss-tool-guard-contract'
                export const inject = ['tools']

                export function apply(ctx) {
                  const timer = setTimeout(async () => {
                    const session = process.env.MOSS_TOOL_GUARD_SESSION_ID
                    const base = {
                      agent: { id: session },
                      // 跳过 DSH 的 checkpoint listener：测试用的 exec 不属于真实 session。
                      parent: {},
                      arguments: { file_path: 'a.txt' },
                      signal: new AbortController().signal,
                    }
                    try {
                      const result = await ctx.waterfall(
                        'tools/execute',
                        { ...base, name: 'read', callId: 'call_allow' },
                        async () => ({ ok: true }),
                      )
                      process.stderr.write('CONTRACT_ALLOW ' + JSON.stringify(result) + '\\n')
                      try {
                        await ctx.waterfall(
                          'tools/execute',
                          { ...base, name: 'bash', callId: 'call_deny', arguments: { command: 'echo x' } },
                          async () => ({ ok: true }),
                        )
                        process.stderr.write('CONTRACT_DENY_MISSED\\n')
                      } catch (error) {
                        process.stderr.write('CONTRACT_DENY ' + error.code + '\\n')
                      }
                    } catch (error) {
                      process.stderr.write('CONTRACT_ERROR ' + error.code + ' ' + error.message + '\\n')
                    }
                    process.exit(0)
                  }, 3000)
                  return () => clearTimeout(timer)
                }
                """;
    }
}
