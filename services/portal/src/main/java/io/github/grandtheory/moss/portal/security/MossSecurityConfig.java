package io.github.grandtheory.moss.portal.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** OIDC client、会话、CSRF、登出和 BFF 路径的访问规则。 */
@Configuration
public class MossSecurityConfig {

    private static final String REGISTRATION_ID = "grandtheory";

    /**
     * DSH 的数据面路径用 Origin 校验兜底，不要求 Moss 的 CSRF token；
     * Moss 自己的页面与动作仍然走 CSRF。
     */
    private static boolean isDshRequest(jakarta.servlet.http.HttpServletRequest request) {
        String uri = request.getRequestURI().substring(request.getContextPath().length());
        for (String own : new String[]{
                "/portal", "/oauth2", "/login", "/logout", "/error", "/403",
                "/logged-out", "/app", "/portal.css", "/favicon.ico",
                "/manifest.webmanifest", "/icons", "/.well-known/assetlinks.json"}) {
            if (uri.equals(own) || uri.startsWith(own + "/")) {
                return false;
            }
        }
        return true;
    }

    @Bean
    public OAuth2AuthorizedClientRepository authorizedClientRepository() {
        return new HttpSessionOAuth2AuthorizedClientRepository();
    }

    @Bean
    public OAuth2AuthorizedClientManager authorizedClientManager(
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientRepository authorizedClients) {
        DefaultOAuth2AuthorizedClientManager manager =
                new DefaultOAuth2AuthorizedClientManager(registrations, authorizedClients);
        OAuth2AuthorizedClientProvider provider = OAuth2AuthorizedClientProviderBuilder.builder()
                .refreshToken()
                .build();
        manager.setAuthorizedClientProvider(provider);
        return manager;
    }

    @Bean
    public MossAccessTokenValidator mossAccessTokenValidator(
            ClientRegistrationRepository registrations,
            MossPortalProperties properties) {
        ClientRegistration registration = registrations.findByRegistrationId(REGISTRATION_ID);
        if (registration == null || registration.getProviderDetails().getIssuerUri() == null) {
            throw new IllegalStateException(
                    "spring.security.oauth2.client.provider.grandtheory.issuer-uri 必填");
        }
        return new MossAccessTokenValidator(
                registration.getProviderDetails().getIssuerUri(),
                properties.audience(), properties.requiredRole());
    }

    @Bean
    public MossOidcUserService mossOidcUserService(
            MossAccessTokenValidator validator,
            MossAssembly assembly,
            MossPortalProperties properties) {
        return new MossOidcUserService(validator, assembly, properties);
    }

    @Bean
    public SecurityFilterChain mossPortalSecurityFilterChain(
            HttpSecurity http,
            ClientRegistrationRepository registrations,
            MossOidcUserService userService,
            MossAccessTokenValidator tokenValidator,
            OAuth2AuthorizedClientManager authorizedClientManager,
            MossPortalProperties properties,
            MossAssembly assembly) throws Exception {
        DefaultOAuth2AuthorizationRequestResolver delegate =
                new DefaultOAuth2AuthorizationRequestResolver(
                        registrations, "/oauth2/authorization");
        delegate.setAuthorizationRequestCustomizer(
                OAuth2AuthorizationRequestCustomizers.withPkce());
        OAuth2AuthorizationRequestResolver resolver =
                new SilentAwareAuthorizationRequestResolver(delegate);

        PortalAuditService audit = assembly.portalAudit();
        MossAuthenticationSuccessHandler success =
                new MossAuthenticationSuccessHandler(properties, audit);
        MossAuthenticationFailureHandler failure =
                new MossAuthenticationFailureHandler(properties, audit);
        MossLogoutSuccessHandler logoutSuccess =
                new MossLogoutSuccessHandler(properties, audit, assembly.notificationService());

        http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(
                                "/portal.css", "/favicon.ico",
                                "/manifest.webmanifest", "/icons/**",
                                "/.well-known/assetlinks.json",
                                "/oauth2/**", "/login/**",
                                "/403", "/error", "/logged-out", "/app", "/app/**",
                                "/portal/notifications/device/**", "/portal/open",
                                "/node-gateway")
                        .permitAll()
                        .requestMatchers("/", "/portal", "/portal/**", "/logout")
                        .authenticated()
                        .anyRequest().authenticated())
                .oauth2Login(oauth -> oauth
                        .authorizationEndpoint(endpoint -> endpoint
                                .authorizationRequestResolver(resolver))
                        .userInfoEndpoint(info -> info.oidcUserService(userService))
                        .successHandler(success)
                        .failureHandler(failure))
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessHandler(logoutSuccess)
                        .deleteCookies("MOSS_SESSION")
                        .invalidateHttpSession(true)
                        .clearAuthentication(true))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(new MossAuthenticationEntryPoint())
                        .accessDeniedHandler(new MossAccessDeniedHandler()))
                .csrf(csrf -> csrf
                        .ignoringRequestMatchers(MossSecurityConfig::isDshRequest)
                        .ignoringRequestMatchers("/portal/notifications/**")
                        .ignoringRequestMatchers("/portal/api/nodes/**")
                        .ignoringRequestMatchers("/portal/api/confirmations/**")
                        .ignoringRequestMatchers("/portal/api/local-sessions/**")
                        .ignoringRequestMatchers("/portal/api/local-files/**")
                        .ignoringRequestMatchers("/node-gateway"))
                .sessionManagement(session -> session
                        .sessionFixation(fixation -> fixation.changeSessionId()))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.sameOrigin()));

        http.addFilterBefore(
                new MossSessionAbsoluteTimeoutFilter(properties), AuthorizationFilter.class);
        http.addFilterAfter(
                new MossTokenRefreshFilter(authorizedClientManager, tokenValidator),
                MossSessionAbsoluteTimeoutFilter.class);
        return http.build();
    }
}
