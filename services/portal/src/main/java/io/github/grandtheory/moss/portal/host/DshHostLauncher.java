package io.github.grandtheory.moss.portal.host;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.harness.DshWebHost;
import io.github.grandtheory.moss.harness.DshWebHostSettings;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.MossWebControl;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 生产 HostLauncher：MossWebControl + stock DSH Web Host + 服务端 Cookie jar。 */
public final class DshHostLauncher implements HostLauncher {

    private static final Logger log = LoggerFactory.getLogger(DshHostLauncher.class);

    private final MossAssembly assembly;
    private final MossPortalProperties properties;

    public DshHostLauncher(MossAssembly assembly, MossPortalProperties properties) {
        this.assembly = assembly;
        this.properties = properties;
    }

    @Override
    public HostRuntime launch(
            PrincipalContext identity, RuntimeLocation location, boolean guardEnabled) {
        String serviceToken = DshWebHost.randomToken();
        MossWebControl control = new MossWebControl(
                assembly.server(),
                assembly.config().tenantId(),
                "grandtheory",
                identity.principal().principalId(),
                identity.principal().displayName(),
                serviceToken,
                guardEnabled ? assembly.toolGuardService() : null,
                assembly.turnLedger(),
                assembly.webTurns(), assembly.taskService(), assembly.attentionService(),
                assembly.resultPackService(), assembly.workbenchEventService(),
                assembly.sessionService(), assembly.attentionPolicyService(),
                assembly.promptPreferencesService(), assembly.notificationService(),
                assembly.assignmentService(), assembly.nodeRegistryService(),
                assembly.nodePreferenceService(), assembly.nodeDirectoryService(),
                assembly.confirmationService(), assembly.nodeAssignmentService(),
                assembly.mainWakeupService(), assembly.localFileService(),
                assembly.nodePolicy());
        control.setWorkerFlow(assembly.serverHostWorkerFlow());
        try {
            control.start();
            control.bind(identity, location.workspaceRoot());
            assembly.nodeAssignmentService().setLocalTurnListener(control::acceptLocalTurnEnded);
            if (guardEnabled && !properties.host().toolGuardAllow().isEmpty()) {
                assembly.grantWebTools(
                        identity.tenant().tenantId(),
                        identity.principal().principalId(),
                        properties.host().toolGuardAllow());
            }
            DshWebHostSettings settings = new DshWebHostSettings(
                    properties.host().profile(),
                    properties.host().command(),
                    properties.host().cwd(),
                    properties.host().root(),
                    properties.host().moduleRoot(),
                    properties.host().bind(),
                    properties.host().port(),
                    properties.host().startTimeout());
            DshWebHost host = DshWebHost.start(
                    assembly.config(), settings, identity, location,
                    control, serviceToken, guardEnabled, assembly.dshProcessLauncher());
            try {
                DshCookieJar cookies = DshCookieJar.exchange(host);
                log.info("moss portal host ready principal={} base={}",
                        identity.principal().principalId(), host.baseUrl());
                return new HostRuntime(control, host, cookies);
            } catch (RuntimeException failure) {
                host.close();
                throw failure;
            }
        } catch (IOException failure) {
            control.close();
            throw new IllegalStateException(
                    "启动 Host 失败: " + failure.getMessage(), failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            control.close();
            throw new IllegalStateException("启动 Host 被中断");
        } catch (RuntimeException failure) {
            control.close();
            throw failure;
        }
    }
}
