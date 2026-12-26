package io.github.grandtheory.moss.projectagent.gateway;

import java.net.URI;
import java.util.Map;

/** WSS 文本帧传输抽象；生产实现 JdkWebSocketTransport，测试可注入内存假实现。 */
public interface GatewayTransport {

    interface Listener {
        void onOpen();

        void onFrame(Map<String, Object> frame);

        void onClosed(int code, String reason);

        void onError(Throwable error);
    }

    void connect(URI uri, String bearerToken, Listener listener);

    void sendText(String text);

    void close(int code, String reason);
}
