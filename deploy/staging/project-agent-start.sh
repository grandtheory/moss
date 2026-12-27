#!/usr/bin/env bash
# systemd ExecStart wrapper for the shared staging Project Agent.
# Reads the root-owned EnvironmentFile (loaded by systemd), translates the
# core/Moss long-lived options to CLI arguments, and execs the jar.
set -euo pipefail

JAR=/srv/moss/staging/services/project-agent/app.jar

die() { echo "moss-staging-project-agent: $*" >&2; exit 1; }

[ -f "$JAR" ] || die "missing $JAR"
for name in MOSS_TENANT_ID MOSS_PROJECT_AGENT_ACCOUNT MOSS_PROJECT_AGENT_STORAGE_ROOT \
            MOSS_DSH_HOME MOSS_DSH_PROFILE MOSS_DSH_VERSION MOSS_PROVIDER MOSS_MODEL; do
  value="${!name:-}"
  [ -n "$value" ] || die "missing required environment $name"
done

exec java -jar "$JAR" \
  --tenant "$MOSS_TENANT_ID" \
  --tenant-name "${MOSS_TENANT_NAME:-Project Agent Staging}" \
  --account-provider "${MOSS_PROJECT_AGENT_ACCOUNT_PROVIDER:-cli}" \
  --account "$MOSS_PROJECT_AGENT_ACCOUNT" \
  --storage-root "$MOSS_PROJECT_AGENT_STORAGE_ROOT" \
  --file-isolation off \
  --dsh-home "$MOSS_DSH_HOME" \
  --dsh-profile "$MOSS_DSH_PROFILE" \
  --dsh-version "$MOSS_DSH_VERSION" \
  --provider "$MOSS_PROVIDER" \
  --model "$MOSS_MODEL" \
  --shutdown-grace "${MOSS_SHUTDOWN_GRACE:-15s}"
