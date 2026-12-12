package io.github.grandtheory.moss.domain;

/**
 * Provider 的协议兼容开关；默认全关，只有明确需要兼容的 provider 才打开。
 *
 * <p>这些开关描述的是“上游协议允许什么”，不是 Moss 的偏好。它们由
 * {@code DshSessionPatch} 投影成 DSH（pi-ai）的 {@code compat} 字段，
 * 让 adapter 按上游契约处理消息，而不是把一种协议的语义猜成另一种。
 *
 * <p>{@code allowUnsignedThinking} 对应 pi-ai 的 {@code allowEmptySignature}：
 * Anthropic 兼容端点（如 MiMo）允许 thinking block 不带 signature；打开后
 * 历史 thinking 会按 thinking 块原样回传，而不是被降级成普通 text。
 * 真 Claude 的签名是必需的，因此不能全局打开。
 */
public record ProviderCompatibility(boolean allowUnsignedThinking) {

    /** 严格按标准协议处理：无签名 thinking 不按 thinking 回传。 */
    public static final ProviderCompatibility STRICT = new ProviderCompatibility(false);

    /** 允许无签名 thinking 的 Anthropic 兼容端点。 */
    public static final ProviderCompatibility UNSIGNED_THINKING = new ProviderCompatibility(true);

    public ProviderCompatibility {
        // 目前只有布尔开关；保留 compact constructor 作为未来扩展点。
    }
}
