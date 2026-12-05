#!/usr/bin/env bash
# First-run layout for the Moss production host. Creates the user, directories,
# systemd unit, nginx site and the shared read-only DSH profile. It never
# renders secrets, installs packages or starts the portal.
#
# Run as root from a checkout after Java 25, Node, dsh, nginx, rsync, setpriv
# and the TLS certificate are in place (see README.md).
#
#   sudo deploy/online/bootstrap.sh
#
# Idempotent: every directory, file and unit is installed by name, so a second
# run changes nothing.
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "bootstrap: run as root" >&2; exit 1; }

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ROOT=/srv/moss/prod
OPT=/opt/moss/prod
DSH_HOME="$OPT/dsh-home"
DSH_ROOT="$OPT/dsh-root"
ENV_DIR=/etc/moss/prod
DOMAIN="${MOSS_PROD_DOMAIN:-moss.grandtheory.cn}"
PORT="${MOSS_PROD_PORT:-18700}"
PROFILE="${MOSS_DSH_PROFILE:-moss-web}"
CERT="${MOSS_TLS_CERT:-/etc/moss/tls/fullchain.pem}"
KEY="${MOSS_TLS_KEY:-/etc/moss/tls/privkey.pem}"
PREWARM_TIMEOUT="${MOSS_PREWARM_TIMEOUT:-300}"
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

die() { echo "bootstrap: $*" >&2; exit 1; }
ok() { printf 'ok   %s\n' "$*"; }

# 依赖安装期间共享 profile 会临时改成 moss 可写；任何退出路径（包括 die）都必须
# 把 root 属主和只读位恢复，避免安装失败后门户能启动在可变 profile 上。
PROFILE_WRITABLE=0
restore_profile_ownership() {
  if [ "$PROFILE_WRITABLE" = 1 ]; then
    chown -R root:root "$DSH_HOME" 2>/dev/null || true
    chmod -R a+rX "$DSH_HOME/profiles" 2>/dev/null || true
    chmod -R a-w "$DSH_HOME/profiles" 2>/dev/null || true
    chmod 755 "$DSH_HOME" "$DSH_HOME/profiles" 2>/dev/null || true
  fi
}
trap restore_profile_ownership EXIT

if ! [[ "$DOMAIN" =~ ^[a-z0-9][a-z0-9.-]*[a-z0-9]$ ]] \
    || printf '%s' "$DOMAIN" | grep -q '\.\.'; then
  die "invalid domain '$DOMAIN'"
fi
[[ "$PORT" =~ ^[0-9]{1,5}$ ]] && [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] \
  || die "invalid port '$PORT'"
[[ "$PROFILE" =~ ^[A-Za-z0-9._-]+$ ]] \
  && [ "$PROFILE" != "." ] && [ "$PROFILE" != ".." ] \
  || die "invalid profile name '$PROFILE'"

# A symlink on a path that a later root step writes through is an attack; the
# deploy scripts refuse them too.
for p in "$ROOT" "$OPT" "$ENV_DIR" "$DSH_HOME" "$DSH_HOME/profiles"; do
  if [ -L "$p" ]; then die "refusing symlink $p"; fi
done

if ! id moss >/dev/null 2>&1; then
  useradd --system --user-group --create-home --shell /usr/sbin/nologin moss
  ok "created user moss"
fi

install -d -o root -g root -m 755 "$ROOT" "$ROOT/releases" "$ROOT/incoming"
# storage.root: Principal 目录由 Workspace.relativePathFor 展开为
# tenants/<tenant>/principals/<principal>，所以这里叫 storage，避免和布局里的
# principals 叠成两层。
install -d -o moss -g moss -m 711 "$ROOT/storage"
install -d -o moss -g moss -m 750 /var/lib/moss/prod /var/log/moss
install -d -o root -g root -m 755 "$OPT" "$DSH_ROOT"
install -d -o root -g root -m 700 "$ENV_DIR"
install -d -o root -g root -m 700 /etc/moss/tls

# Rendered env lives here; deploys move a validated copy into place.
[ -f "$ENV_DIR/portal.env" ] || install -m 600 -o root -g root /dev/null "$ENV_DIR/portal.env"

JAVA="$(command -v java || true)"
[ -n "$JAVA" ] || die "java is not on PATH"
# The install runs as moss; root's PATH is not enough (nvm/corepack under root's
# home is often not executable by moss). Use the same PATH as the systemd unit.
runuser -u moss -- env PATH="$SERVICE_PATH" \
  sh -c 'command -v dsh >/dev/null && command -v pnpm >/dev/null && command -v node >/dev/null' \
  || die "dsh/pnpm/node are not reachable by user moss with the service PATH"
install -m 644 "$HERE/moss-portal.service.in" /etc/systemd/system/moss-portal.service.tmp
sed -i "s|@JAVA@|$JAVA|g" /etc/systemd/system/moss-portal.service.tmp
mv -f /etc/systemd/system/moss-portal.service.tmp /etc/systemd/system/moss-portal.service
systemctl daemon-reload
systemctl enable moss-portal.service >/dev/null 2>&1 || true
ok "systemd unit moss-portal.service (java $JAVA)"

install -m 755 "$HERE/deploy.sh" /usr/local/sbin/moss-online.sh
install -m 755 "$HERE/host-check.sh" /usr/local/sbin/moss-online-host-check.sh
# A reference copy only: bootstrap always runs from a checkout. Keeping it on
# the host lets the deploy workflow refuse a layout script that changed since
# the last bootstrap.
install -m 755 "$HERE/bootstrap.sh" /usr/local/sbin/moss-online-bootstrap.sh
install -m 644 "$HERE/README.md" "$ROOT/README.md"
ok "host scripts installed"

# Shared DSH profile. install-profile.mjs is cheap and always safe to rerun; a
# dsh start (which installs node_modules) only runs when the dependency set is
# new or missing. Dependency changes must go through bootstrap, not a deploy.
profile_dir="$DSH_HOME/profiles/$PROFILE"
src="$REPO/web/src"
[ -f "$src/install-profile.mjs" ] \
  || die "no web/src/install-profile.mjs under $REPO; run from a checkout"
install -d -o root -g root -m 755 "$DSH_HOME" "$DSH_HOME/profiles"
node "$src/install-profile.mjs" \
  --home "$DSH_HOME" --profile "$PROFILE" --source "$src"
# Bootstrap owns the pnpm build policy. Rolling back to an older SHA checks out
# that SHA's web/src, whose install-profile predates `strictDepBuilds: false`;
# merge it here so the dependency install still works on pnpm 11+.
workspace_yaml="$profile_dir/pnpm-workspace.yaml"
if grep -Eq '^strictDepBuilds:' "$workspace_yaml"; then
  grep -Eq '^strictDepBuilds:[[:space:]]*false([[:space:]]|$)' "$workspace_yaml" \
    || die "profile pnpm-workspace.yaml sets strictDepBuilds to something other than false"
else
  printf '\nstrictDepBuilds: false\n' >> "$workspace_yaml"
fi
after="$(sha256sum "$profile_dir/package.json" | cut -d' ' -f1)"
deps_marker="$profile_dir/.moss-deps"
marker_hash=""
[ -f "$deps_marker" ] && marker_hash="$(tr -d '\n' < "$deps_marker")"
need_install=0
[ -d "$profile_dir/node_modules" ] || need_install=1
# The marker is written only after dsh exits healthy. A half-finished install
# leaves no marker (or an old one), so a rerun retries instead of trusting a
# directory that merely exists.
if [ "$marker_hash" != "$after" ]; then need_install=1; fi
if [ "$need_install" = 1 ]; then
  # dsh runs as moss so dependency install scripts never run as root. A
  # previously published profile is 0555; chown alone does not grant write
  # access, so restore the owner write bit for the install and drop it again
  # afterwards.
  rm -f "$deps_marker"
  PROFILE_WRITABLE=1
  chown -R moss:moss "$DSH_HOME"
  chmod -R u+w "$DSH_HOME"
  log="$(mktemp)"
  # Booting dsh alone does not install the profile's dependencies; the plugin
  # manager does, through pnpm. Do it explicitly so `.moss-deps` means a real
  # node_modules tree, not just a profile that happened to boot from the
  # globally installed bundles.
  echo "installing DSH profile dependencies (may take a few minutes)…"
  # CI=1 would make pnpm default to --frozen-lockfile; the dependency-change and
  # rollback flows rewrite package.json, so the lockfile must be allowed to move.
  if ! runuser -u moss -- env PATH="$SERVICE_PATH" CI=1 DSH_HOME="$DSH_HOME" \
      dsh plugin --profile "$PROFILE" install --no-frozen-lockfile \
      </dev/null >"$log" 2>&1; then
    tail -n 40 "$log" >&2 || true
    rm -f "$log"
    die "DSH profile dependency install failed (see output above)"
  fi
  : > "$log"
  setsid runuser -u moss -- env PATH="$SERVICE_PATH" DSH_HOME="$DSH_HOME" \
    dsh --profile "$PROFILE" --no-open --host 127.0.0.1 --port 0 \
    </dev/null >"$log" 2>&1 &
  dsh_pid=$!
  ready=0
  deadline=$((SECONDS + PREWARM_TIMEOUT))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if grep -q '^dsh web: http://' "$log"; then ready=1; break; fi
    if ! kill -0 "$dsh_pid" 2>/dev/null; then break; fi
    sleep 2
  done
  kill -TERM -- "-$dsh_pid" 2>/dev/null || true
  wait "$dsh_pid" 2>/dev/null || true
  # Do not publish a marker while any member of the install group still runs.
  for _ in 1 2 3; do
    kill -0 -- "-$dsh_pid" 2>/dev/null || break
    sleep 1
  done
  kill -KILL -- "-$dsh_pid" 2>/dev/null || true
  wait "$dsh_pid" 2>/dev/null || true
  if [ "$ready" != 1 ]; then
    tail -n 40 "$log" >&2 || true
    rm -f "$log"
    die "DSH profile did not become ready within ${PREWARM_TIMEOUT}s (see output above)"
  fi
  rm -f "$log"
  printf '%s\n' "$after" > "$deps_marker"
  ok "DSH profile $PROFILE dependencies installed"
else
  ok "DSH profile $PROFILE dependencies unchanged"
fi
chown -R root:root "$DSH_HOME"
chmod -R a+rX "$DSH_HOME/profiles"
touch "$profile_dir/.moss-prewarmed"
chmod -R a-w "$DSH_HOME/profiles"
chmod 755 "$DSH_HOME" "$DSH_HOME/profiles"
chmod -R a+rX "$profile_dir"
PROFILE_WRITABLE=0

[ -r "$CERT" ] && [ -r "$KEY" ] \
  || die "TLS certificate pair missing ($CERT, $KEY); install it before bootstrap"

sed -e "s|@DOMAIN@|$DOMAIN|g" \
    -e "s|@PORT@|$PORT|g" \
    -e "s|@CERT@|$CERT|g" \
    -e "s|@KEY@|$KEY|g" \
    "$HERE/nginx.conf.in" > /etc/nginx/conf.d/moss-prod.conf.tmp
mv -f /etc/nginx/conf.d/moss-prod.conf.tmp /etc/nginx/conf.d/moss-prod.conf
chmod 644 /etc/nginx/conf.d/moss-prod.conf
install -d -o root -g root -m 755 /var/www/letsencrypt
nginx -t
if systemctl is-active --quiet nginx; then
  systemctl reload nginx
else
  systemctl start nginx
fi
ok "nginx site $DOMAIN on 443 -> 127.0.0.1:$PORT"

echo "production host layout ready; run moss-online-host-check.sh next."
