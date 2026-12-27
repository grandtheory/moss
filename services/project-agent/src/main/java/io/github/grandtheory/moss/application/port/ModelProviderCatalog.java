package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.ModelProvider;

/** 全局 Provider 目录；K1 是部署侧只读实现。 */
public interface ModelProviderCatalog {

    List<ModelProvider> list();

    Optional<ModelProvider> find(String providerId);
}
