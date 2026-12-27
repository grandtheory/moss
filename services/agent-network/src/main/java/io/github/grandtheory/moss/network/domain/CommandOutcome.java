package io.github.grandtheory.moss.network.domain;

public record CommandOutcome(Ack ack, Result result) {

    public CommandOutcome {
        NetworkChecks.present(ack, "ack");
        NetworkChecks.present(result, "result");
    }
}
