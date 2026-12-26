package io.github.grandtheory.moss.application.port;

/** 节点流式响应回调（文件下载）。 */
public interface NodeStreamSink {

    void onChunk(byte[] data);

    void onEnd(long size);

    void onError(String code, String message);
}
