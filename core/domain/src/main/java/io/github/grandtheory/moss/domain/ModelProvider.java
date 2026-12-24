package io.github.grandtheory.moss.domain;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 全局只读的 Provider 描述；Agent 只能通过 id 选择它。
 *
 * <p>这里只声明协议、端点、密钥环境变量名与模型清单，不保存密钥本身。
 */
public record ModelProvider(
        String providerId,
        String displayName,
        String api,
        String baseUrl,
        String apiKeyEnv,
        List<ProviderModel> models,
        ProviderCompatibility compatibility) {

    /** Anthropic Messages 协议标识；无签名 thinking 开关只对这一协议投影。 */
    public static final String ANTHROPIC_MESSAGES = "anthropic-messages";

    /** Moss 自动路由 provider 的内部 api 标识；只用于内部标记，不投影到 llm-pi-ai。 */
    public static final String MOSS_AUTO_ROUTE = "moss-auto";

    private static final Pattern PROVIDER_ID = Pattern.compile("[a-z][a-z0-9_-]*");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** 未声明兼容开关的 provider 按严格协议处理。 */
    public ModelProvider(
            String providerId,
            String displayName,
            String api,
            String baseUrl,
            String apiKeyEnv,
            List<ProviderModel> models) {
        this(providerId, displayName, api, baseUrl, apiKeyEnv, models,
                ProviderCompatibility.STRICT);
    }

    public ModelProvider {
        DomainChecks.requireText(providerId, "providerId");
        if (!PROVIDER_ID.matcher(providerId).matches()) {
            throw new IllegalArgumentException("providerId 只允许小写字母、数字、_ 和 -: " + providerId);
        }
        DomainChecks.requireText(displayName, "displayName");
        DomainChecks.requireText(api, "api");
        baseUrl = requireHttpUrl(baseUrl);
        if (apiKeyEnv != null && !apiKeyEnv.isBlank() && !ENV_NAME.matcher(apiKeyEnv).matches()) {
            throw new IllegalArgumentException("apiKeyEnv 不是合法环境变量名: " + apiKeyEnv);
        }
        apiKeyEnv = apiKeyEnv == null || apiKeyEnv.isBlank() ? null : apiKeyEnv;
        models = models == null ? List.of() : List.copyOf(models);
        if (models.isEmpty()) {
            throw new IllegalArgumentException("models 不能为空: " + providerId);
        }
        Set<String> ids = models.stream().map(ProviderModel::modelId).collect(Collectors.toSet());
        if (ids.size() != models.size()) {
            throw new IllegalArgumentException("models 的 modelId 不能重复: " + providerId);
        }
        compatibility = compatibility == null ? ProviderCompatibility.STRICT : compatibility;
    }

    /** 返回该 provider 中的模型；不存在时为空。 */
    public java.util.Optional<ProviderModel> model(String modelId) {
        return models.stream().filter(model -> model.modelId().equals(modelId)).findFirst();
    }

    private static String requireHttpUrl(String value) {
        DomainChecks.requireText(value, "baseUrl");
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null) {
                throw new IllegalArgumentException("baseUrl 必须是 http/https 绝对 URL: " + value);
            }
            return value;
        } catch (URISyntaxException failure) {
            throw new IllegalArgumentException("baseUrl 不是合法 URL: " + value, failure);
        }
    }
}
