# Moss

Moss is a multi-tenant agent framework built on DSH (`@deepseek-ai/dsh`). This repository is the workspace: the framework kernel, agent definitions and adapters live together, with the kernel under `core/`.

## Status

**Bootstrap.** The headless core, the local DSH adapter, PostgreSQL persistence (v3), per-Principal file isolation (v4, Linux/`setpriv`), Agent configuration with Session-level model selection (v5, application services; no management entry yet), the in-process host with `moss serve` (v6: idle reaping, explicit stop, graceful SIGTERM shutdown), and the Tool Guard kernel for platform authorization, cross-Principal/external approval, turn binding and tool audit (C2a) are in place. The C2b DSH plugin, approval UI and management surface are not. Real-DSH cross-model verification is still manual and has not been run. Channel adapters are next. This is not production-ready.

## Layout

```text
core/          framework kernel (Maven multi-module)
  domain/      pure model
  application/ use cases + ports
  adapters/    DSH runtime, PostgreSQL persistence and POSIX filesystem (implemented)
  harness/     headless CLI, long-running host, composition root, contract tests
agents/        future: Agent definitions
channels/      future: Feishu and other channels
docs/          architecture, decisions, delivery units (start at docs/README.md)
.dev-sop/      project SOP: profile, audit, release
scripts/       repository checks
deploy/        private, not in this repository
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

- PostgreSQL is the authority for identity, ownership and session binding; C2a adds `principal_roles`/`principal_tool_grants` and append-only tool audit facts. Event ledger and management surface are planned.
- NAS stores Workspace files and DSH session bytes.
- DSH is a replaceable execution kernel behind `KernelRuntimeFactory`; the local adapter is implemented in `core/adapters/dsh`.
- Per-Principal UID is the file-access hard boundary (v4): Runtime starts via `setpriv` as the Principal UID, with 700 directories and a private `DSH_HOME`. `--file-isolation=off` exists only for local development and must not be treated as isolation.
- Agent configuration (v5): each Agent stores a default model and persona; the provider catalog is a build-time read-only directory (adding a provider needs a release); Session model selection restarts the Runtime and resumes the same DSH session. There is no CLI/HTTP management entry yet.
- Long-running host (v6): `MossAssembly` is the single composition root for `MossHarness` and `moss serve`; `MossServer` tracks in-flight turns, reaps idle Runtimes, and shuts down within a bounded grace period. DSH still owns session persistence/resume; Moss owns when the process starts and stops. `moss serve` has no public control channel; with `--tool-guard=on` it opens only a loopback Tool Guard endpoint (`127.0.0.1`, random port) for the DSH plugin.

Read:

- [Architecture overview](docs/architecture/overview.md)
- [Code map: where the framework lives](docs/architecture/code-map.md)
- [System diagram](docs/architecture/system-diagram.html)
- [ADR 0001: security boundary](docs/decisions/0001-security-boundary.md)
- [Repository policy](docs/repository-policy.md)

## Build

Requires JDK 25 and Maven 3.9+.

```bash
mvn -f core/pom.xml verify
```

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
