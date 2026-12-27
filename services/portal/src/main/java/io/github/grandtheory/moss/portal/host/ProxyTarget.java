package io.github.grandtheory.moss.portal.host;

/** 反代需要的最小 Host 视图：origin + 服务端 Cookie；便于用 fake Host 测代理。 */
public interface ProxyTarget {

    String baseUrl();

    DshCookieJar cookies();
}
