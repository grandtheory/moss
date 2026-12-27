package io.github.grandtheory.moss.application.port;

import java.util.Map;

/** 节点命名帧流回调（本地会话流 / 只读文件字节流）。 */
public interface NodeFrameStreamSink {

    void onItem(Map<String, Object> frame);

    void onError(Map<String, Object> frame);

    void onEnd(Map<String, Object> frame);
}
