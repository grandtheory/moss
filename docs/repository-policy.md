# Repository policy

## One core

`core/` is the only framework kernel. It owns the domain model, application ports, runtime seam, persistence contracts and the headless harness.

Agents and channels do not fork the core. They depend on its ports and published artifacts.

## Agents

A Principal Agent is a business identity, not a code repository: it is a row in `principals` plus a Workspace and an Agent configuration. Its prompt, skills and tool policy can be versioned as data.

SubAgents are runtime roles spawned within a session. They are not independent Principals unless promoted deliberately.

Agent definitions start in `agents/`. Split an agent into its own repository only when it has independent code, release cadence and ownership.

## Channels

Feishu and other channels live in `channels/` (or separate adapter repositories) and depend on `core`. `core` never depends on a channel.

## Deploy

Production manifests, environment configuration and secrets live in a private deployment repository. The public repository contains no credentials.

## Compatibility

- `core` is versioned as a unit; its internal modules (`domain`, `application`, `adapters`, `harness`) share the same version.
- Adapters outside this repository (channels, separate agents) pin a compatible `core` version.
- Compatibility shims must name an owner and a removal condition.
