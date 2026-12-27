package io.github.grandtheory.moss.portal.security;

import java.util.Collection;
import java.util.Map;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;

import io.github.grandtheory.moss.application.PrincipalContext;

/**
 * OIDC 用户 + Moss Principal 归属链 + 当前 access token。
 *
 * <p>refresh 只更新 access token / 显示名，不重建 Principal；身份仍由 sub 固定。
 */
public final class MossOidcUser implements OidcUser {

    private final OidcUser delegate;
    private final PrincipalContext identity;
    private volatile Jwt accessToken;
    private volatile String displayName;

    public MossOidcUser(
            OidcUser delegate, PrincipalContext identity, Jwt accessToken, String displayName) {
        this.delegate = delegate;
        this.identity = identity;
        this.accessToken = accessToken;
        this.displayName = displayName;
    }

    public PrincipalContext identity() {
        return identity;
    }

    public Jwt accessToken() {
        return accessToken;
    }

    /** name claim 缺失时为 null；界面回退到“你好 / 当前账号”。 */
    public String displayName() {
        return displayName;
    }

    public void updateAccessToken(Jwt token, String name) {
        this.accessToken = token;
        this.displayName = name;
    }

    @Override
    public Map<String, Object> getClaims() {
        return delegate.getClaims();
    }

    @Override
    public OidcIdToken getIdToken() {
        return delegate.getIdToken();
    }

    @Override
    public OidcUserInfo getUserInfo() {
        return delegate.getUserInfo();
    }

    @Override
    public Map<String, Object> getAttributes() {
        return delegate.getAttributes();
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return delegate.getAuthorities();
    }

    @Override
    public String getName() {
        return delegate.getName();
    }
}
