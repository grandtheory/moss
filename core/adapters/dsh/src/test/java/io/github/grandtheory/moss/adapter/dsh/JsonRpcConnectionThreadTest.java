package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.OutputStream;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 读子进程 stdout 是阻塞的 native I/O：reader 若跑在虚拟线程上会 pin 住 carrier；
 * JDK 只临时补 spare carrier，spare 空闲约 30s 退休后不再补偿。这里守住它必须
 * 是平台线程。
 */
class JsonRpcConnectionThreadTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @Test
    void readerRunsOnDaemonPlatformThread() {
        JsonRpcConnection connection = new JsonRpcConnection(
                InputStream.nullInputStream(), OutputStream.nullOutputStream(), MAPPER,
                handler());
        try {
            Thread reader = connection.readerThread();

            assertThat(reader.isVirtual()).isFalse();
            assertThat(reader.isDaemon()).isTrue();
            assertThat(reader.getName()).isEqualTo("dsh-jsonrpc-reader");
        } finally {
            connection.close();
        }
    }

    @Test
    void readerUsesGivenThreadName() {
        JsonRpcConnection connection = new JsonRpcConnection(
                InputStream.nullInputStream(), OutputStream.nullOutputStream(), MAPPER,
                handler(), "dsh-jsonrpc-reader-123");
        try {
            assertThat(connection.readerThread().getName())
                    .isEqualTo("dsh-jsonrpc-reader-123");
        } finally {
            connection.close();
        }
    }

    private static JsonRpcConnection.Handler handler() {
        return new JsonRpcConnection.Handler() {
            @Override
            public void onNotification(String method, JsonNode params) {
            }
        };
    }
}
