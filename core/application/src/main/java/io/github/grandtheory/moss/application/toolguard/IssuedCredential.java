package io.github.grandtheory.moss.application.toolguard;

/** 注入 DSH 子进程的 Tool Guard 凭据。 */
public record IssuedCredential(String token, String baseUrl) {

    public IssuedCredential {
        if (token == null || token.isBlank() || baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("token/baseUrl 不能为空");
        }
    }
}
