#!/usr/bin/env bash
# Check the production host before a deploy. Prints one line per item and
# exits non-zero if anything required is missing.
#
#   sudo deploy/online/host-check.sh
#
# The deploy passes MOSS_DSH_PROFILE; the other defaults match the runbook.
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }

ROOT=/srv/moss/prod
STORAGE="$ROOT/storage"
OPT=/opt/moss/prod
DSH_HOME="$OPT/dsh-home"
ENV_FILE=/etc/moss/prod/portal.env
PROFILE="${MOSS_DSH_PROFILE:-moss-web}"
CERT="${MOSS_TLS_CERT:-/etc/moss/tls/fullchain.pem}"
KEY="${MOSS_TLS_KEY:-/etc/moss/tls/privkey.pem}"
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

missing=0
ok() { printf 'ok   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*" >&2; missing=$((missing + 1)); }

need_cmd() {
  if command -v "$1" >/dev/null 2>&1; then ok "command $1"; else bad "command $1 is missing"; fi
}

for cmd in java node dsh pnpm nginx curl rsync sha256sum ss flock systemctl \
           setpriv chown runuser setsid cmp mktemp tar openssl; do
  need_cmd "$cmd"
done

if command -v rsync >/dev/null 2>&1; then
  version="$(rsync --version | awk 'NR==1 {print $3}')"
  if [ "$(printf '%s\n%s\n' 3.1.0 "$version" | sort -V | head -n1)" = "3.1.0" ]; then
    ok "rsync $version"
  else
    bad "rsync >= 3.1 is required for --chown (found ${version:-unknown})"
  fi
fi

if id moss >/dev/null 2>&1; then ok "user moss"; else bad "user moss is missing (run bootstrap.sh)"; fi

if id moss >/dev/null 2>&1; then
  if runuser -u moss -- env -i PATH="$SERVICE_PATH" sh -c \
      'cd / && command -v java >/dev/null && command -v node >/dev/null && command -v dsh >/dev/null && command -v pnpm >/dev/null'; then
    ok "java, node, dsh and pnpm are on the moss service PATH"
  else
    bad "java, node, dsh or pnpm is not reachable by user moss with PATH=$SERVICE_PATH"
  fi
fi

# setpriv must be able to switch to a principal UID; this also proves the
# deploy host's util-linux is new enough for --clear-groups.
if command -v setpriv >/dev/null 2>&1; then
  # Use the exact options the launcher uses; an old util-linux that rejects
  # --inh-caps/--ambient-caps must fail here, not at the first Host start.
  if uid="$(setpriv --reuid=31000 --regid=31000 --clear-groups \
      --inh-caps=-all --ambient-caps=-all -- id -u 2>/dev/null)" \
      && [ "$uid" = 31000 ]; then
    ok "setpriv can switch to a principal UID and clear caps"
  else
    bad "setpriv with the launcher options does not switch UID on this host"
  fi
fi

for d in "$ROOT" "$ROOT/releases" "$ROOT/incoming" "$STORAGE" \
         "$DSH_HOME/profiles" "$OPT/dsh-root" /etc/moss/prod /etc/moss/tls \
         /etc/nginx/conf.d; do
  if [ -d "$d" ]; then ok "dir $d"; else bad "dir $d is missing (run bootstrap.sh)"; fi
done

for p in "$ROOT" "$ROOT/releases" "$ROOT/incoming"; do
  if [ -L "$p" ]; then
    bad "$p is a symlink"
  elif [ "$(stat -c '%U:%G %a' "$p" 2>/dev/null)" = "root:root 755" ]; then
    ok "$p is root:root 0755"
  else
    bad "$p must be root:root 0755 (re-run bootstrap.sh)"
  fi
done

if [ -L "$STORAGE" ]; then
  bad "$STORAGE is a symlink"
elif [ "$(stat -c '%U:%G %a' "$STORAGE" 2>/dev/null)" = "moss:moss 711" ]; then
  ok "$STORAGE is moss:moss 0711"
else
  bad "$STORAGE must be moss:moss 0711 (re-run bootstrap.sh)"
fi

profile_dir="$DSH_HOME/profiles/$PROFILE"
# An empty/partial node_modules also "exists"; require the pinned DSH package so
# a failed pnpm run cannot pass this check.
if [ -f "$profile_dir/node_modules/@deepseek-ai/dsh-llm-pi-ai/package.json" ]; then
  ok "DSH shared profile $PROFILE"
else
  bad "DSH shared profile $PROFILE has no installed dependencies; re-run bootstrap.sh"
fi
if [ -f "$profile_dir/.moss-prewarmed" ]; then
  ok "shared profile prewarm marker"
else
  bad "shared profile marker $profile_dir/.moss-prewarmed is missing (run bootstrap.sh)"
fi
# The dependency marker is written only after a healthy dsh install; the
# package.json hash catches a half-finished or stale node_modules.
if [ -f "$profile_dir/package.json" ] && [ -f "$profile_dir/.moss-deps" ]; then
  want="$(sha256sum "$profile_dir/package.json" | cut -d' ' -f1)"
  got="$(tr -d '\n' < "$profile_dir/.moss-deps")"
  if [ "$want" = "$got" ]; then
    ok "shared profile dependencies match package.json"
  else
    bad "shared profile dependencies are stale or incomplete (re-run bootstrap.sh)"
  fi
else
  bad "shared profile dependency marker $profile_dir/.moss-deps is missing (re-run bootstrap.sh)"
fi
if [ -d "$DSH_HOME/profiles" ]; then
  mode="$(stat -c '%a' "$DSH_HOME/profiles" 2>/dev/null || true)"
  # 555 or 755: group/other must not be able to write the shared profile.
  if [ -n "$mode" ] && [ $(( 8#$mode & 0022 )) -eq 0 ]; then
    ok "shared profiles are not group/other writable ($mode)"
  else
    bad "shared profiles must not be group/other writable (mode ${mode:-unknown})"
  fi
  # Principal UIDs are not the owner; they need other read+traverse.
  if [ -n "$mode" ] && [ $(( 8#$mode & 0005 )) -eq 5 ]; then
    ok "shared profiles are other-readable ($mode)"
  else
    bad "shared profiles must be other-readable (mode ${mode:-unknown})"
  fi
fi
if [ -d "$profile_dir" ]; then
  # D3 promises the profile subtree carries no write bit at all (0555/0444,
  # owner included) and that Principal UIDs can read and enter all of it.
  # -type f -o -type d: a symlink's own mode is 0777 on Linux and carries no
  # write semantics; node_modules/.bin is full of them.
  writable="$(find "$profile_dir" \( -type f -o -type d \) -perm /222 \
    -print -quit 2>/dev/null || true)"
  if [ -z "$writable" ]; then
    ok "shared profile subtree has no write bits"
  else
    bad "shared profile subtree is writable: $writable"
  fi
  unreadable="$(find "$profile_dir" \( -type f -o -type d \) ! -perm -004 \
    -print -quit 2>/dev/null || true)"
  if [ -z "$unreadable" ]; then
    ok "shared profile subtree is other-readable"
  else
    bad "shared profile subtree is not other-readable: $unreadable"
  fi
  notraverse="$(find "$profile_dir" -type d ! -perm -001 \
    -print -quit 2>/dev/null || true)"
  if [ -z "$notraverse" ]; then
    ok "shared profile directories are other-enterable"
  else
    bad "shared profile directory is not other-enterable: $notraverse"
  fi
  pmode="$(stat -c '%a' "$profile_dir" 2>/dev/null || true)"
  if [ -n "$pmode" ] && [ $(( 8#$pmode & 0005 )) -eq 5 ]; then
    ok "shared profile is other-readable ($pmode)"
  else
    bad "shared profile must be other-readable (mode ${pmode:-unknown})"
  fi
fi

# The unit's capabilities are what makes setpriv work without running portal as
# root. A unit edited without them must fail here, before a deploy.
if command -v systemctl >/dev/null 2>&1; then
  caps="$(systemctl show -p AmbientCapabilities --value moss-portal.service 2>/dev/null || true)"
  missing_caps=""
  for cap in cap_setuid cap_setgid cap_chown cap_fowner cap_dac_override cap_kill; do
    printf '%s' "$caps" | grep -Eq "(^| )$cap( |$)" \
      || missing_caps="$missing_caps $cap"
  done
  if [ -z "$missing_caps" ]; then
    ok "moss-portal.service has all ambient capabilities"
  else
    bad "moss-portal.service is missing ambient caps:$missing_caps (re-run bootstrap.sh)"
  fi
fi

# nginx and portal.env are rendered from different places; a port or hostname
# mismatch would pass the loopback health check and fail on the public URL.
env_host=""
if [ -f "$ENV_FILE" ] && [ -s "$ENV_FILE" ]; then
  env_port="$(sed -n 's/^MOSS_PORTAL_PORT="\{0,1\}\([0-9][0-9]*\)"\{0,1\}$/\1/p' \
    "$ENV_FILE" | head -1)"
  env_base="$(sed -n 's/^MOSS_PORTAL_BASE_URL="\{0,1\}\([^"]*\)"\{0,1\}$/\1/p' \
    "$ENV_FILE" | head -1)"
  if [ -n "$env_port" ]; then
    if grep -Eq "proxy_pass http://127\\.0\\.0\\.1:$env_port;" \
        /etc/nginx/conf.d/moss-prod.conf 2>/dev/null; then
      ok "nginx proxies to portal env port $env_port"
    else
      bad "nginx does not proxy to MOSS_PORTAL_PORT=$env_port (re-run bootstrap.sh with MOSS_PROD_PORT=$env_port)"
    fi
  fi
  if [ -n "$env_base" ]; then
    env_host="${env_base#https://}"
    env_host="${env_host%%/*}"
    if grep -Eq "^[[:space:]]*server_name[[:space:]]+$env_host;" \
        /etc/nginx/conf.d/moss-prod.conf 2>/dev/null; then
      ok "nginx server_name matches $env_host"
    else
      bad "nginx server_name does not match MOSS_PORTAL_BASE_URL host $env_host"
    fi
  fi
fi

if [ -f /etc/nginx/conf.d/moss-prod.conf ]; then
  ok "nginx site /etc/nginx/conf.d/moss-prod.conf"
else
  bad "nginx site /etc/nginx/conf.d/moss-prod.conf is missing (run bootstrap.sh)"
fi

if [ -f /etc/systemd/system/moss-portal.service ]; then
  ok "systemd unit moss-portal.service"
else
  bad "systemd unit moss-portal.service is missing (run bootstrap.sh)"
fi

if [ -r "$CERT" ] && [ -r "$KEY" ]; then
  ok "TLS certificate $CERT"
  if [ -n "${env_host:-}" ]; then
    if ! openssl x509 -help 2>&1 | grep -q -- '-checkhost'; then
      ok "TLS hostname check skipped (openssl lacks -checkhost)"
    elif openssl x509 -in "$CERT" -noout -checkhost "$env_host" >/dev/null 2>&1; then
      ok "TLS certificate covers $env_host"
    else
      bad "TLS certificate does not cover $env_host"
    fi
  fi
else
  bad "TLS certificate pair is missing or unreadable ($CERT, $KEY)"
fi

if command -v java >/dev/null 2>&1; then
  version="$(java -version 2>&1 | awk -F[\".] 'NR==1 {print $2}')"
  if [ "${version:-0}" -ge 25 ] 2>/dev/null; then
    ok "java $version"
  else
    bad "java 25 is required (found ${version:-unknown})"
  fi
fi

# The portal runs node as user moss; validate that binary, not root's.
node_cmd() {
  if id moss >/dev/null 2>&1; then
    runuser -u moss -- env -i PATH="$SERVICE_PATH" node "$@"
  else
    node "$@"
  fi
}
if command -v node >/dev/null 2>&1; then
  node_version="$(node_cmd -v 2>/dev/null || true)"
  if [ -n "$node_version" ] && node_cmd -e 'const [a,b,c]=process.versions.node.split(".").map(Number); process.exit((a===24 && (b>22 || (b===22 && c>=3))) || a>26 || (a===26 && (b>13 || (b===13 && c>=1))) ? 0 : 1)' 2>/dev/null; then
    ok "node $node_version"
  else
    bad "node ${node_version:-unknown} is unsupported (DSH 0.2.3 needs ^24.22.3 || >=26.13.1)"
  fi
fi
if command -v dsh >/dev/null 2>&1; then ok "dsh present"; fi

if systemctl is-active --quiet nginx; then ok "nginx is running"; else bad "nginx is not running"; fi
if nginx -t >/dev/null 2>&1; then ok "nginx configuration"; else bad "nginx -t failed"; fi

if [ "$missing" -ne 0 ]; then
  echo "$missing required item(s) missing" >&2
  exit 1
fi
echo "host check passed"
