# Moss

Moss is a multi-tenant agent framework built on DSH (`@deepseek-ai/dsh`). This repository is the workspace: the framework kernel, agent definitions and adapters live together, with the kernel under `core/`.

## Status

**Bootstrap.** The headless core and the local DSH adapter are in place (fake-DSH tested; a real DSH turn is pending server credentials). PostgreSQL persistence and per-Principal file isolation are next. This is not production-ready.

## Layout

```text
core/          framework kernel (Maven multi-module)
  domain/      pure model
  application/ use cases + ports
  adapters/    DSH runtime (implemented), PostgreSQL (planned)
  harness/     headless CLI + contract tests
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
       └─ Session (binding + summary)
            └─ Runtime (one active session, one runtime)
```

- PostgreSQL is the authority for identity, ownership, permissions and audit.
- NAS stores Workspace files and DSH session bytes.
- DSH is a replaceable execution kernel behind `KernelRuntimeFactory`; the local adapter is implemented in `core/adapters/dsh`.
- Per-Principal UID is the **designed** hard boundary for file access; it is not implemented yet (see Status), and `bash` currently inherits the gateway UID.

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
