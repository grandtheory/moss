# Moss

Moss is a multi-tenant agent framework built on DSH (`@deepseek-ai/dsh`). It separates the management plane, the execution plane and the storage plane:

- **PostgreSQL** is the authority for Tenant, Principal, Workspace, Agent, Session binding and audit.
- **NAS** stores Workspace files and DSH session bytes.
- **DSH** is a replaceable execution kernel behind `KernelRuntimeFactory`.
- **Per-Principal UID** is the hard boundary for file access; `bash` gets `EACCES` instead of asking a gateway.

The repository is the public, channel-agnostic core. Feishu and other channels are adapters added later. Production deployment, secrets and environment configuration live in a separate private repository.

## Status

**Bootstrap.** The model and boundaries are defined; the headless harness and adapters are being built. This is not production-ready and does not yet provide file isolation.

## Architecture

```text
Tenant
  └─ Principal (human / agent)
       ├─ Workspace (1:1)
       ├─ Agent (main@<principal>)
       └─ Session (binding + summary)
            └─ Runtime (one active session, one runtime)
```

Read:

- [Architecture overview](docs/architecture/overview.md)
- [Code map: where the framework lives](docs/architecture/code-map.md)
- [System diagram](docs/architecture/system-diagram.html)
- [ADR 0001: security boundary](docs/decisions/0001-security-boundary.md)

## Repository layout

```text
domain/            pure model; no Spring, JDBC, filesystem or process
application/       use cases and ports
adapters/
  dsh/             DSH stdio JSON-RPC and event translation
  postgres/        JDBC persistence
harness/           headless CLI and contract tests
docs/              architecture and decisions
```

Dependency direction is enforced by ArchUnit in `harness`:

```text
domain ← application ← adapters
                ↖ harness
```

## Build

Requires JDK 25 and Maven 3.9+.

```bash
mvn verify
```

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
