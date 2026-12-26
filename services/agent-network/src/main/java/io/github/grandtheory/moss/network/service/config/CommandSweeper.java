package io.github.grandtheory.moss.network.service.config;

import io.github.grandtheory.moss.network.service.application.CommandService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class CommandSweeper {
    private final CommandService commands;

    public CommandSweeper(CommandService commands) {
        this.commands = commands;
    }

    @Scheduled(fixedDelayString = "${moss.agent-network.command-sweep-ms:1000}")
    public void sweep() {
        commands.sweepExpired();
    }
}
