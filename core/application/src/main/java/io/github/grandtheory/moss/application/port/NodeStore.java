package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.Node;

/** 本地节点注册表；server 节点不入表。 */
public interface NodeStore {

    Node create(Node node);

    Optional<Node> find(String nodeId);

    Optional<Node> findByTokenHash(String tokenHash);

    void update(Node node);
}
