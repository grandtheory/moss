package io.github.grandtheory.moss.portal.host;

/** 代理请求到达时 Host 尚未 READY；调用方决定跳页面还是回 503。 */
public final class HostNotReadyException extends RuntimeException {

    private final HostStatus status;

    public HostNotReadyException(HostStatus status) {
        super("Host 未就绪: " + status.state());
        this.status = status;
    }

    public HostStatus status() {
        return status;
    }
}
