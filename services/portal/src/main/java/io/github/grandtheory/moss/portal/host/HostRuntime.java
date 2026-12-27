package io.github.grandtheory.moss.portal.host;

import io.github.grandtheory.moss.harness.DshWebHost;
import io.github.grandtheory.moss.harness.MossWebControl;

/** 一个已 ready 的 Host：Control、Node 进程和 DSH Cookie jar。 */
public record HostRuntime(
        MossWebControl control,
        DshWebHost host,
        DshCookieJar cookies) implements ProxyTarget, AutoCloseable {

    public String baseUrl() {
        return host.baseUrl();
    }

    @Override
    public void close() {
        try {
            host.close();
        } finally {
            control.close();
        }
    }
}
