package io.github.grandtheory.moss.application.port;

import java.time.Duration;
import java.util.Map;

/** Control/Portal 到已连接节点的命令与流；实现由 harness NodeConnectionHub 提供。 */
public interface NodeConnectionPort {

    boolean isConnected(String nodeId);

    /** 发送请求并等待同 requestId 的 *.result / error 帧。 */
    Map<String, Object> request(String nodeId, Map<String, Object> frame, Duration timeout);

    void send(String nodeId, Map<String, Object> frame);

    /** 发起流式请求（file.download.open），chunk/end/error 回调 sink；返回 requestId。 */
    String openStream(String nodeId, Map<String, Object> frame, NodeStreamSink sink,
                      Duration timeout);

    void cancelStream(String nodeId, String requestId);

    /** 打开命名帧流（local.session.stream.* / local.file.*）；返回 streamId。 */
    default String openEventStream(String nodeId, Map<String, Object> frame,
                                   NodeFrameStreamSink sink, Duration timeout) {
        throw new UnsupportedOperationException("event streams not supported");
    }

    /** 取消命名帧流。 */
    default void cancelEventStream(String nodeId, String streamId) {
        throw new UnsupportedOperationException("event streams not supported");
    }

    void disconnect(String nodeId, int code, String reason);

    /** 仅测试/演练用：注入离线或返回响应。 */
    default void resetForTest(String nodeId) {
    }
}
