# Moss

Moss is a multi-tenant agent framework built on DSH (`@deepseek-ai/dsh`). This repository is the workspace: the framework kernel, agent definitions and adapters live together, with the kernel under `core/`.

## Status

**Bootstrap.** The headless core, the local DSH adapter, PostgreSQL persistence (v3), per-Principal file isolation (v4, Linux/`setpriv`), Agent configuration with Session-level model selection (v5, application services; no management entry yet), the in-process host with `moss serve` (v6: idle reaping, explicit stop, graceful SIGTERM shutdown), the Tool Guard kernel (C2a), the DSH execution plugin for platform allow/deny (v7), the v9 Web entry (`moss web`: one Principal per stock DSH Host, session adoption, turn authorization, tool guard, PG audit), the v10 portal (`services/portal`, moved from `core/portal` in v46: Grand Theory OIDC login, `sub → Principal`, lazy Host manager, root-path HTTP/WS/SSE BFF (internal `/workbench/` prefix), `portal_events` audit), the v11 staging pipeline, and the v12 online pipeline are in place. v12 also launches each Web Host with its Principal UID/`DSH_HOME` (portal as `moss` + ambient caps, caps cleared across `setpriv`) and opens admission to any Grand Theory principal holding the `moss` role. v14 adds the personal workbench: one MainSession per Principal, Tasks (UI: projects) with Attention and ResultPacks, `session_spawn` workers behind DSH native approval, and a Web UI extension (project tree, pending queue, inbox); product events persist in PG `session_events`. v14 is validated locally with `mvn -f core/pom.xml verify`, `node --test web/test/*.test.mjs`, and `python3 scripts/check_docs.py`. v27 turns Tasks into light projects (title/description/project prompt) and lets the MainSession inspect, continue and stop project sessions through `session_overview` / `session_continue` / `session_stop`; see [`docs/versions/v27-main-dispatch/`](docs/versions/v27-main-dispatch/) and [ADR 0029](docs/decisions/0029-light-projects-and-session-continuation.md). v31 moves the production egress to a CI/CD-managed mihomo policy proxy and adds `web_search` through a Volcengine-backed DSH provider; see [`docs/versions/v31-web-egress-search/`](docs/versions/v31-web-egress-search/) and [ADR 0033](docs/decisions/0033-web-egress-and-search.md). v32 resumes queued user steering after a stopped turn. v33 reports completed or failed project-session (WORKER) turns triggered by the main session back to MAIN as a self-contained brief and wakes it; it adds `lastTurn` to session views, `report-context` and `SESSION_REPORTED`; see [`docs/versions/v33-session-report/`](docs/versions/v33-session-report/) and [ADR 0034](docs/decisions/0034-child-session-completion-report.md). v34 upgrades the main session without modifying DSH core: plan-level one-time confirmation dispatch via `session_dispatch` (`moss-main-dispatch` plugin), pending-interaction relay and native-confirmed approval decisions via `attention_answer` / `attention_decide` (`moss-pending-interactions` plugin), `session_detail` / `subagent_stop` / `session_stop clearQueue`, the independent `SessionState` + `SessionStateProjector` read model, DORMANT lifecycle for Host dispose (V11), and a sidebar 「全部 / 活跃 N」 view toggle; see [`docs/versions/v34-main-session/`](docs/versions/v34-main-session/) and [ADR 0035](docs/decisions/0035-main-session-dispatch-and-session-lifecycle.md). v35 adds Android TWA session-completion notifications without GMS/FCM: a native foreground service in the TWA shell keeps an authenticated SSE connection to Portal, Web settings pair/test/unbind devices, completion events from `TURN_ENDED` (V12) are queued per device for 24h and deduplicated/ACKed, and notification clicks deep-link through `/portal/open` into the target session; see [`docs/versions/v35-app-notifications/`](docs/versions/v35-app-notifications/) and [ADR 0036](docs/decisions/0036-android-completion-notifications.md). v37 (current delivery) adds the single-node A2A Task-style Assignment ledger (`assignments` / `assignment_deliveries` / `assignment_reports`, V13), fact-derived stages, `Moss Agent Envelope v1`, Control Assignment APIs, dispatch-before-prompt integration for `session_continue` / `session_spawn` / `session_dispatch`, Report-before-wake persistence, stop/clearQueue cancellation facts, event/Attention attribution, restart/report recovery, and the workbench chat envelope blocks (right-aligned type-colored ASSIGNMENT/REPORT cards with collapse, icon-only clean-body copy, host file-preview artifacts and many-artifact folding); see [`docs/versions/v37-delegation-core/`](docs/versions/v37-delegation-core/), [`interface.md`](docs/versions/v37-delegation-core/interface.md), and [ADR 0038](docs/decisions/0038-assignment-ledger-and-agent-envelope.md). Cross-Principal/external approval UI, UI convergence (P4), and the management surface are not. v9 has local PG-backed UAT evidence; the v12 production path is a single-host pilot. v46 (PR #91 rework) keeps the shared kernel in `core/{domain,application,adapters,harness}`, moves the server Web entry to `services/portal`, and makes `services/project-agent` depend on same-version core Maven artifacts plus `cn.grandtheory:lattice-sdk:1.2.0` (no copied core source/resources; see [`docs/versions/v46-project-agent-sdk/`](docs/versions/v46-project-agent-sdk/) and [ADR 0050](docs/decisions/0050-core-shared-kernel-and-two-services.md)). v47 integrates Portal with Lattice and local Project Agents: one Main Agent Lattice node per Principal (`main@<principalId>`, `moss.main-agent`), PEER edge discovery without binding UI, Portal-managed in-memory node credentials, a read-only 5-operation BFF + SSE proxy with edge revalidation, and a v38-style read-through workbench view mixing local projects into the existing project list with offline placeholders and no server-side metadata cache; see [`docs/versions/v47-portal-agent-onboarding/`](docs/versions/v47-portal-agent-onboarding/) and [ADR 0051](docs/decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md). Channel adapters are next. This is not production-ready.

## Layout

```text
core/          shared kernel (Maven multi-module; no deployable entry)
  domain/      pure model
  application/ use cases + ports
  adapters/    DSH runtime, PostgreSQL persistence and POSIX filesystem (implemented)
  harness/     headless CLI, long-running host, composition root, contract tests, shared resources
services/      deployable services
  portal/      server-side Moss Web entry (Spring Boot; OIDC, BFF, Host manager; v47 read-only local-agent BFF/SSE + Lattice SDK 1.2.0; artifact moss-portal)
  project-agent/ local Project Agent (Spring Boot; depends on core artifacts + Lattice SDK 1.2.0)
  agent-network/ legacy Agent Network service directory (Lattice repo owns the live service)
agents/        future: Agent definitions
channels/      future: Feishu and other channels
docs/          architecture, decisions, delivery units (start at docs/README.md)
.dev-sop/      project SOP: profile, audit, release
scripts/       repository checks
deploy/staging/ pre-release host layout and scripts (no secrets)
deploy/online/  production host layout and scripts (no secrets)
```

The kernel is versioned as a unit. Agents and channels graft onto `core` through explicit contracts; they do not fork it.

## Architecture

```text
Tenant
  └─ Principal (human / agent)
       ├─ Workspace (1:1)
       ├─ Agent (main@<principal>)
       └─ Session (binding)
            └─ Runtime (one active session, one runtime)
```

- PostgreSQL is the authority for identity, ownership and session binding; C2a adds `principal_roles`/`principal_tool_grants` and append-only tool audit facts; v14 adds Task / Attention / ResultPack and `session_events`. A unified cross-entry Turn ledger and the management surface are planned.
- NAS stores Workspace files and DSH session bytes.
- DSH is a replaceable execution kernel behind `KernelRuntimeFactory`; the local adapter is implemented in `core/adapters/dsh`.
- Per-Principal UID is the file-access hard boundary (v4): Runtime starts via `setpriv` as the Principal UID, with 700 directories and a private `DSH_HOME`. `--file-isolation=off` exists only for local development and must not be treated as isolation.
- Agent configuration (v5): each Agent stores a default model and persona; the provider catalog is a build-time read-only directory (adding a provider needs a release); Session model selection restarts the Runtime and resumes the same DSH session. There is no CLI/HTTP management entry yet.
- Long-running host (v6) and Tool Guard execution (v7): `MossAssembly` is the single composition root; `MossServer` tracks in-flight turns, reaps idle Runtimes, and shuts down within a bounded grace period. With `--tool-guard=on`, `moss serve` opens a loopback Tool Guard endpoint (`127.0.0.1`, random port), installs the `moss-tool-guard` DSH plugin into each Principal's private `DSH_HOME`, and enforces platform allow/deny on every tool dispatch. Approvals stay off in v7: would-be asks are denied with `E_APPROVAL_NOT_ENABLED`; DSH's own self-consent is not bridged.

Read:

- [Architecture overview](docs/architecture/overview.md)
- [Code map: where the framework lives](docs/architecture/code-map.md)
- [System diagram](docs/architecture/system-diagram.html)
- [ADR 0001: security boundary](docs/decisions/0001-security-boundary.md)
- [Repository policy](docs/repository-policy.md)

## Build

Requires JDK 25 and Maven 3.9+.

```bash
# Shared kernel tests, then install same-version core artifacts for services
mvn -B -ntp -f core/pom.xml verify
mvn -B -ntp -f core/pom.xml install -DskipTests

# Deployable services (portal/project-agent embed core jars in BOOT-INF/lib; agent-network is standalone)
mvn -B -ntp -f services/portal/pom.xml verify
mvn -B -ntp -f services/project-agent/pom.xml verify
mvn -B -ntp -f services/agent-network/pom.xml verify
```

Both `services/portal` (v47) and `services/project-agent` resolve `cn.grandtheory:lattice-sdk:1.2.0` from GitHub Packages (repository id `github`, `read:packages` credentials; online/staging builds inject `LATTICE_PACKAGES_TOKEN`); core install alone needs no packages credentials. Services do not copy core source or resources; the two executable jars (`moss-portal-*.jar`, `moss-project-agent-*.jar`) embed core jars and do not need core deployed separately. Local Agent integration in Portal is off by default (`moss.portal.local-agent.enabled=false`); private deployments set `MOSS_PORTAL_LOCAL_AGENT_ENABLED` and `MOSS_LATTICE_*` in `portal.env`/`instance.env`.

Dependency direction is enforced by ArchUnit:

```text
core/domain ← core/application ← core/adapters
                     ↑
              core/harness（组装所有层）
```

## Development

Every change follows the project SOP: read [`.dev-sop/profile.md`](.dev-sop/profile.md) and [`.dev-sop/audit.md`](.dev-sop/audit.md) before starting; the process itself is the `code-dev-sop` skill. The repository conventions and red lines are in [`CLAUDE.md`](CLAUDE.md).

## Repository policy

One core, agent definitions as data, channels as adapters, public code with private deploy. See [docs/repository-policy.md](docs/repository-policy.md).

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
