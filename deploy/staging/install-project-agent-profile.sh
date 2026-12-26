#!/usr/bin/env bash
# Install the SDK/stdio DSH profile used by the shared staging Project Agent
# into the shared template DSH home. Run as root on the staging host after
# bootstrap has created the moss user and template directory.
#
#   sudo deploy/staging/install-project-agent-profile.sh [profile] [dsh-version]
#
# Defaults: profile=moss-poc, dsh-version=0.2.3-alpha.2.
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }

PROFILE="${1:-moss-poc}"
VERSION="${2:-0.2.3-alpha.2}"
TEMPLATE="${MOSS_DSH_TEMPLATE:-/opt/moss/staging/template/dsh-home}"
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

die() { echo "install-project-agent-profile: $*" >&2; exit 1; }

[[ "$PROFILE" =~ ^[A-Za-z0-9._-]+$ ]] && [ "$PROFILE" != "." ] && [ "$PROFILE" != ".." ] \
  || die "invalid profile name '$PROFILE'"
[[ "$VERSION" =~ ^[A-Za-z0-9._-]+$ ]] || die "invalid DSH version '$VERSION'"
id moss >/dev/null 2>&1 || die "user moss is missing (run bootstrap.sh first)"
[ -d "$TEMPLATE" ] || die "missing template DSH home $TEMPLATE (run bootstrap.sh first)"

profile_dir="$TEMPLATE/profiles/$PROFILE"
install -d -o moss -g moss -m 700 "$TEMPLATE/profiles" "$profile_dir"

tmp="$(mktemp -d "/var/tmp/moss-profile-$PROFILE.XXXXXX")"
trap 'rm -rf "$tmp"' EXIT

cat > "$tmp/package.json" <<EOF
{
  "name": "dsh-profile-$PROFILE",
  "private": true,
  "dependencies": {
    "@deepseek-ai/dsh-llm-pi-ai": "$VERSION"
  },
  "dsh": {
    "profile": {
      "bundles": [
        "@deepseek-ai/dsh-base",
        "@deepseek-ai/dsh-sdk-app"
      ]
    }
  }
}
EOF

cat > "$tmp/pnpm-workspace.yaml" <<'EOF'
packages:
  - .

nodeLinker: hoisted
autoInstallPeers: true
strictDepBuilds: false
EOF

cat > "$tmp/cordis.yml" <<'EOF'
# Composed from bundle patches and cordis.patch.yml; do not edit.
[]
EOF

cat > "$tmp/cordis.patch.yml" <<'EOF'
# Your patch layer for this dsh profile, applied after every bundle layer.
[]
EOF

install -o moss -g moss -m 640 "$tmp/package.json" "$profile_dir/package.json"
install -o moss -g moss -m 640 "$tmp/pnpm-workspace.yaml" "$profile_dir/pnpm-workspace.yaml"
if [ ! -f "$profile_dir/cordis.yml" ]; then
  install -o moss -g moss -m 640 "$tmp/cordis.yml" "$profile_dir/cordis.yml"
fi
if [ ! -f "$profile_dir/cordis.patch.yml" ]; then
  install -o moss -g moss -m 640 "$tmp/cordis.patch.yml" "$profile_dir/cordis.patch.yml"
fi
chown -R moss:moss "$profile_dir"

echo "installing DSH profile $PROFILE ($VERSION) dependencies; this may take a few minutes..."
if ! runuser -u moss -- env PATH="$SERVICE_PATH" DSH_HOME="$TEMPLATE" \
    dsh plugin --profile "$PROFILE" install --no-frozen-lockfile \
    </dev/null; then
  die "DSH profile dependency install failed"
fi

[ -d "$profile_dir/node_modules" ] \
  || die "profile $PROFILE has no node_modules after install"
echo "DSH profile $PROFILE ready at $profile_dir"
