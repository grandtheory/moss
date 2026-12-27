package io.github.grandtheory.moss.network.domain;

import java.util.List;

public record AgentPage(List<AgentInstance> items, String nextCursor) {

    public AgentPage {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
