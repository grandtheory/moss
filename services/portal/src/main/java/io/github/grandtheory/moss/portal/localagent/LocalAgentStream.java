package io.github.grandtheory.moss.portal.localagent;

import java.time.Duration;

/** Portal SSE 代理持有的上游 Lattice 事件流句柄。 */
public interface LocalAgentStream extends AutoCloseable {

    /** 阻塞到上游结束/超时/被关闭；返回 true 表示在超时前结束。 */
    boolean awaitTermination(Duration timeout) throws InterruptedException;

    /** 上游流错误码；正常关闭为 null。 */
    String errorCode();

    @Override
    void close();
}
