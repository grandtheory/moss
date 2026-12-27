package io.github.grandtheory.moss.network.service.adapter.http;

import io.github.grandtheory.moss.network.service.application.CommandService;
import io.github.grandtheory.moss.network.service.application.DirectoryService;
import io.github.grandtheory.moss.network.service.application.port.CallerAuthenticator;
import io.github.grandtheory.moss.network.service.config.AgentNetworkProperties;
import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.CommandRequest;
import io.github.grandtheory.moss.network.service.domain.CommandResult;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/agents/{agentId}/commands")
public class AgentCommandController {
    private final CommandService commands;
    private final DirectoryService directory;
    private final CallerAuthenticator callers;
    private final AgentNetworkProperties properties;

    public AgentCommandController(CommandService commands, DirectoryService directory,
                                  CallerAuthenticator callers, AgentNetworkProperties properties) {
        this.commands = commands;
        this.directory = directory;
        this.callers = callers;
        this.properties = properties;
    }

    @PostMapping
    public ApiModels.CommandOutcome submit(
            @PathVariable String agentId,
            @RequestBody ApiModels.CommandSubmission submission,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        String sourceRef = callers.authenticate(authorization, explicitSourceRef);
        CommandRequest request = new CommandRequest(agentId, submission.operation(), submission.args(),
                submission.headers(), submission.idempotencyKey(), submission.correlationId(),
                submission.deadlineAt());
        CommandResult result = commands.submitAndWait(request, sourceRef, null, "API",
                Duration.ofMillis(properties.getCommandTimeoutMs()));
        return ApiMapper.outcome(result);
    }

    @GetMapping("/{commandId}")
    public AgentCommand command(
            @PathVariable String agentId,
            @PathVariable String commandId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        directory.get(agentId);
        AgentCommand command = commands.command(commandId);
        if (!command.targetAgentId().equals(agentId)) {
            throw new NetworkException(NetworkErrorCode.NOT_FOUND, "command not found");
        }
        return command;
    }
}
