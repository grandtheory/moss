# Moss

Moss is a multi-tenant agent framework built on DSH (`@deepseek-ai/dsh`). This repository is the workspace: the framework kernel, agent definitions and adapters live together, with the kernel under `core/`.

## Status

**Bootstrap.** The model and boundaries are defined; the headless harness and adapters are being built. This is not production-ready and does not yet provide file isolation.

## Layout

```text
core/          framework kernel (Maven multi-module)
  domain/      pure model
  application/ use cases + ports
  adapters/    DSH runtime, PostgreSQL
  harness/     headless CLI + contract tests
agents/        future: Agent definitions
channels/      future: Feishu and other channels
docs/          repository policy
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
- DSH is a replaceable execution kernel behind `KernelRuntimeFactory`.
- Per-Principal UID is the hard boundary for file access; `bash` gets `EACCES` instead of asking a gateway.

Read:

- [Architecture overview](core/docs/architecture/overview.md)
- [Code map: where the framework lives](core/docs/architecture/code-map.md)
- [System diagram](core/docs/architecture/system-diagram.html)
- [ADR 0001: security boundary](core/docs/decisions/0001-security-boundary.md)
- [Repository policy](docs/repository-policy.md)

## Build

Requires JDK 25 and Maven 3.9+.

```bash
mvn -f core/pom.xml verify
```

Dependency direction is enforced by ArchUnit:

```text
core/domain ← core/application ← core/adapters
                       ↖ core/harness
```

## Repository policy

- `core` is the only framework kernel. Do not fork it per agent.
- Agent definitions live in `agents/` until an agent has independent code, release cadence and ownership; only then split it into its own repository.
- Channel adapters live in `channels/` and depend on `core`; `core` never depends on them.
- Production deployment, secrets and environment configuration live in a private repository. This repository contains no secrets.
- Public code, private deploy.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
