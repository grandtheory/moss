#!/usr/bin/env bash
# Put a prepared release on the production host.
#
#   moss-online.sh deploy <sha>
#   moss-online.sh status
#
# The workflow uploads <sha>/{portal.jar,web-src.tar.gz,portal.env} into
# /srv/moss/prod/incoming/<sha> first. This script stages a new release,
# refreshes the shared DSH profile, switches `current` and the env file,
# restarts moss-portal.service and waits for health. Any failure after the
# switch restores the previous release and env; a failure before it leaves the
# running portal untouched.
#
# Run as root on the production host.
set -euo pipefail

ROOT=/srv/moss/prod
OPT=/opt/moss/prod
DSH_HOME="$OPT/dsh-home"
ENV_DIR=/etc/moss/prod
ENV_FILE="$ENV_DIR/portal.env"
EGRESS_DIR="$OPT/egress"
EGRESS_ENV="$ENV_DIR/egress.conf"
EGRESS_UNIT=/etc/systemd/system/mihomo.service
PORTAL_DROPIN_DIR=/etc/systemd/system/moss-portal.service.d
UNIT=moss-portal.service
PROFILE="${MOSS_DSH_PROFILE:-moss-web}"
# 与 systemd unit 相同的 PATH：profile 安装要从 `dsh --dump-default-config` 生成
# preset override，root 自己的 PATH 往往找不到 dsh。
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
KEEP_RELEASES="${MOSS_KEEP_RELEASES:-5}"
HEALTH_SECONDS="${MOSS_HEALTH_SECONDS:-180}"
LOCK=/run/lock/moss-online.lock

die() { echo "moss-online: $*" >&2; exit 1; }
valid_sha() { [[ "$1" =~ ^[0-9a-f]{40}$ ]]; }

G_DEPLOY_OK=0
G_SWITCHED=0
G_INCOMING=""
G_OLD_SHA=""
G_TMP=""
G_PROBE=""

cleanup() {
  local status=$?
  if [ -n "${G_TMP:-}" ] && [ -e "$G_TMP" ]; then rm -rf -- "$G_TMP"; fi
  if [ -n "${G_PROBE:-}" ] && [ -e "$G_PROBE" ]; then rm -rf -- "$G_PROBE"; fi
  if [ -n "${G_INCOMING:-}" ] && [ -e "$G_INCOMING" ]; then rm -rf -- "$G_INCOMING"; fi
  if [ "$G_DEPLOY_OK" = 1 ]; then
    rm -f "$ENV_FILE.prev"
    return "$status"
  fi
  if [ "$G_SWITCHED" != 1 ]; then
    return "$status"
  fi
  echo "moss-online: deploy failed; rolling back" >&2
  if [ -n "$G_OLD_SHA" ] && [ -d "$ROOT/releases/$G_OLD_SHA" ]; then
    if [ -f "$ENV_FILE.prev" ]; then mv -f "$ENV_FILE.prev" "$ENV_FILE"; fi
    ln -sfn "releases/$G_OLD_SHA" "$ROOT/.current.tmp"
    mv -Tf "$ROOT/.current.tmp" "$ROOT/current"
    systemctl restart "$UNIT" >/dev/null 2>&1 || true
    local port
    port="$(env_port)" || port=""
    if [ -n "$port" ] && wait_health "$port" 60; then
      echo "moss-online: rolled back to $G_OLD_SHA; portal is healthy" >&2
    else
      echo "moss-online: rolled back to $G_OLD_SHA, but health did not recover" >&2
    fi
  else
    systemctl stop "$UNIT" >/dev/null 2>&1 || true
    # No previous release: leave no `current` pointing at a release that never
    # passed health, otherwise a manual start brings the bad version back.
    rm -f "$ROOT/current" "$ROOT/.current.tmp"
    echo "moss-online: no previous release; $UNIT stopped and current removed" >&2
  fi
  return "$status"
}

env_port() {
  sed -n 's/^MOSS_PORTAL_PORT="\([0-9][0-9]*\)"$/\1/p' "$ENV_FILE" | head -1
}

wait_health() {
  local port=$1
  local seconds=${2:-$HEALTH_SECONDS}
  local deadline=$((SECONDS + seconds))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if curl -fsS --max-time 2 "http://127.0.0.1:$port/portal.css" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  return 1
}

check_redirect() {
  local port=$1 result
  result="$(curl -s -o /dev/null --max-time 5 \
    -w '%{http_code} %{redirect_url}' "http://127.0.0.1:$port/portal")" || return 1
  [[ "$result" == 302* ]] || return 1
  [[ "$result" == *"/oauth2/authorization/grandtheory"* ]]
}

# A release that changes the profile's dependency set needs a real install,
# which the portal (running as `moss`, against a root-owned tree) cannot do.
# Compare the would-be profile dependency files in a throwaway home and fail
# before touching the live profile. pnpm-workspace.yaml carries the overrides,
# so it is part of the dependency set.
require_profile_dependencies() {
  local source=$1 probe expected actual marker
  probe="$(mktemp -d)"
  G_PROBE="$probe"
  PATH="$SERVICE_PATH" node "$source/install-profile.mjs" \
    --home "$probe" --profile "$PROFILE" --source "$source" \
    --dsh-command-json '["dsh"]' >/dev/null
  expected="$probe/profiles/$PROFILE"
  actual="$DSH_HOME/profiles/$PROFILE"
  if [ ! -f "$actual/package.json" ] || [ ! -f "$actual/pnpm-workspace.yaml" ]; then
    die "shared profile is not installed; run deploy/online/bootstrap.sh first"
  fi
  if ! cmp -s "$expected/package.json" "$actual/package.json" \
      || ! cmp -s "$expected/pnpm-workspace.yaml" "$actual/pnpm-workspace.yaml"; then
    die "profile dependency set changed; run deploy/online/bootstrap.sh on the host before deploying this release"
  fi
  marker="$actual/.moss-deps"
  if [ ! -f "$marker" ] \
      || [ "$(tr -d '\n' < "$marker")" != "$(sha256sum "$expected/package.json" | cut -d' ' -f1)" ]; then
    die "profile dependencies are missing or incomplete; run deploy/online/bootstrap.sh on the host"
  fi
  rm -rf -- "$probe"
  G_PROBE=""
}

# nginx is rendered by bootstrap, env by the deploy. Compare the env that is
# about to be installed, before touching current or the running unit, so a
# changed PROD_PORT/PROD_BASE_URL cannot pass a loopback health check while the
# public URL still points elsewhere.
require_nginx_matches() {
  local envfile=$1 port base host
  port="$(sed -n 's/^MOSS_PORTAL_PORT="\{0,1\}\([0-9][0-9]*\)"\{0,1\}$/\1/p' \
    "$envfile" | head -1)"
  base="$(sed -n 's/^MOSS_PORTAL_BASE_URL="\{0,1\}\([^"]*\)"\{0,1\}$/\1/p' \
    "$envfile" | head -1)"
  [ -n "$port" ] || die "$envfile has no MOSS_PORTAL_PORT"
  grep -Eq "proxy_pass http://127\\.0\\.0\\.1:$port;" /etc/nginx/conf.d/moss-prod.conf \
    || die "nginx does not proxy to $port; re-run bootstrap.sh with MOSS_PROD_PORT=$port"
  if [ -n "$base" ]; then
    host="${base#https://}"
    host="${host%%/*}"
    # The host must be on the block that proxies to the portal, not merely
    # anywhere in the file: a legacy block also carries a server_name and is a
    # 301, not a portal entry point.
    awk -v host="$host" -v port="$port" '
      /^[[:space:]]*server[[:space:]]*\{/ { inblk = 1; depth = 1; sn = 0; pp = 0; next }
      inblk {
        line = $0
        if (line ~ /^[[:space:]]*server_name[[:space:]]/) {
          n = split(line, a, " ")
          for (i = 2; i <= n; i++) { gsub(/;/, "", a[i]); if (a[i] == host) sn = 1 }
        }
        if (line ~ /^[[:space:]]*proxy_pass[[:space:]]/) {
          n = split(line, a, " ")
          for (i = 2; i <= n; i++) { gsub(/;/, "", a[i]); if (a[i] == "http://127.0.0.1:" port) pp = 1 }
        }
        opened = gsub(/\{/, "{", line)
        closed = gsub(/\}/, "}", line)
        depth += opened - closed
        if (depth <= 0) { if (sn && pp) found = 1; inblk = 0 }
      }
      END { exit found ? 0 : 1 }' /etc/nginx/conf.d/moss-prod.conf \
      || die "nginx does not proxy $host to 127.0.0.1:$port; re-run bootstrap.sh with MOSS_PROD_DOMAIN=$host MOSS_PROD_PORT=$port"
  fi
}

refresh_profile() {
  local source=$1
  [ -f "$source/install-profile.mjs" ] \
    || die "release is missing web/src/install-profile.mjs"
  PATH="$SERVICE_PATH" node "$source/install-profile.mjs" \
    --home "$DSH_HOME" --profile "$PROFILE" --source "$source" \
    --dsh-command-json '["dsh"]' >/dev/null
  # A release built before `strictDepBuilds` existed (rollback) would otherwise
  # strip the setting; keep the shared profile's pnpm policy deployment-owned.
  local workspace_yaml="$DSH_HOME/profiles/$PROFILE/pnpm-workspace.yaml"
  if grep -Eq '^strictDepBuilds:' "$workspace_yaml"; then
    grep -Eq '^strictDepBuilds:[[:space:]]*false([[:space:]]|$)' "$workspace_yaml" \
      || die "profile pnpm-workspace.yaml sets strictDepBuilds to something other than false"
  else
    printf '\nstrictDepBuilds: false\n' >> "$workspace_yaml"
  fi
  touch "$DSH_HOME/profiles/$PROFILE/.moss-prewarmed"
  chown -R root:root "$DSH_HOME"
  chmod -R a+rX "$DSH_HOME/profiles"
  chmod -R a-w "$DSH_HOME/profiles"
  chmod 755 "$DSH_HOME" "$DSH_HOME/profiles"
  chmod -R a+rX "$DSH_HOME/profiles/$PROFILE"
}

# 还原上一份出口安装（替换/daemon-reload/restart 失败时调用）。没有备份说明
# 是首次安装：撤掉刚装的文件并停掉单元，别把主机卡在坏配置上。
restore_egress() {
  local backup=$1 f had_previous=0
  # 备份里任何一项都说明“以前装过”（含手工迁移前的 unit/drop-in）。逐项恢复：
  # 备份有的放回，备份没有的删掉本次新写的；只有备份完全为空才是首次安装。
  for f in mihomo geosite.dat config.yaml version mihomo.service portal-egress.conf egress.conf; do
    if [ -f "$backup/$f" ]; then had_previous=1; break; fi
  done
  if [ "$had_previous" = 1 ]; then
    for f in mihomo geosite.dat config.yaml version; do
      if [ -f "$backup/$f" ]; then mv -f "$backup/$f" "$EGRESS_DIR/$f"; else rm -f "$EGRESS_DIR/$f"; fi
    done
    if [ -f "$backup/mihomo.service" ]; then
      mv -f "$backup/mihomo.service" "$EGRESS_UNIT"
    else
      rm -f "$EGRESS_UNIT"
    fi
    if [ -f "$backup/portal-egress.conf" ]; then
      mv -f "$backup/portal-egress.conf" "$PORTAL_DROPIN_DIR/egress.conf"
    else
      rm -f "$PORTAL_DROPIN_DIR/egress.conf"
    fi
    if [ -f "$backup/egress.conf" ]; then
      mv -f "$backup/egress.conf" "$EGRESS_ENV"
    else
      rm -f "$EGRESS_ENV"
    fi
    systemctl daemon-reload
    systemctl restart mihomo >/dev/null 2>&1 || true
    echo "restored the previous egress install" >&2
  else
    rm -f "$EGRESS_DIR/mihomo" "$EGRESS_DIR/geosite.dat" \
          "$EGRESS_DIR/config.yaml" "$EGRESS_DIR/version" "$EGRESS_UNIT" \
          "$PORTAL_DROPIN_DIR/egress.conf" "$EGRESS_ENV"
    systemctl daemon-reload
    systemctl stop mihomo >/dev/null 2>&1 || true
    systemctl disable mihomo >/dev/null 2>&1 || true
    echo "removed the first egress install" >&2
  fi
  rm -rf -- "$backup"
}

# 安装/刷新出口服务。失败时停在旧 release：本函数在切 current 之前调用。
# 顺序：校验 checksum → 用新二进制/新 geosite 解析新配置 → 备份 → 原子替换
# → daemon-reload → restart → 等 active；失败则恢复备份并重启旧配置。
install_egress() {
  local incoming=$1 f stage backup healthy=0
  if [ ! -f "$incoming/mihomo" ]; then
    # 回滚到一个没有 egress 产物的旧 build：保留主机现有的出口安装。
    [ -f "$EGRESS_DIR/version" ] \
      || die "release has no egress assets and the host has no egress install"
    echo "release has no egress assets; keeping the installed egress"
    return 0
  fi
  for f in mihomo mihomo.sha256 geosite.dat geosite.sha256 version \
           mihomo-config.yaml egress.conf mihomo.service moss-portal-egress.conf; do
    [ -f "$incoming/$f" ] && [ ! -L "$incoming/$f" ] \
      || die "missing or symlinked $incoming/$f"
  done
  ( cd "$incoming" && sha256sum -c mihomo.sha256 && sha256sum -c geosite.sha256 ) \
    || die "egress artifact checksum failed"

  stage="$EGRESS_DIR/.stage.$$"
  backup="$EGRESS_DIR/.backup.$$"
  rm -rf -- "$stage" "$backup"
  install -d -o root -g root -m 755 "$EGRESS_DIR"
  # 上次部署被杀时可能留下含凭据的临时目录；deploy 有 flock，不担心并发。
  find "$EGRESS_DIR" -maxdepth 1 -type d \
    \( -name '.stage.*' -o -name '.backup.*' \) -exec rm -rf -- {} + 2>/dev/null || true
  install -d -o root -g root -m 700 "$stage"
  install -m 0755 -o root -g root "$incoming/mihomo" "$stage/mihomo"
  install -m 0644 -o root -g root "$incoming/geosite.dat" "$stage/geosite.dat"
  install -m 0600 -o root -g root "$incoming/mihomo-config.yaml" "$stage/config.yaml"
  install -m 0644 -o root -g root "$incoming/version" "$stage/version"
  install -m 0644 -o root -g root "$incoming/mihomo.service" "$stage/mihomo.service"
  install -m 0644 -o root -g root "$incoming/moss-portal-egress.conf" "$stage/portal-egress.conf"
  install -m 0600 -o root -g root "$incoming/egress.conf" "$stage/egress.conf"

  # 坏配置在碰线上文件之前失败；-d 指向 incoming，让它读到随产物下发的 geosite。
  "$stage/mihomo" -t -d "$incoming" -f "$incoming/mihomo-config.yaml" >/dev/null \
    || { rm -rf -- "$stage"; die "mihomo rejected the rendered configuration"; }

  install -d -o root -g root -m 700 "$backup"
  for f in mihomo geosite.dat config.yaml version; do
    if [ -f "$EGRESS_DIR/$f" ]; then cp -p "$EGRESS_DIR/$f" "$backup/$f"; fi
  done
  if [ -f "$EGRESS_UNIT" ]; then cp -p "$EGRESS_UNIT" "$backup/mihomo.service"; fi
  if [ -f "$PORTAL_DROPIN_DIR/egress.conf" ]; then
    cp -p "$PORTAL_DROPIN_DIR/egress.conf" "$backup/portal-egress.conf"
  fi
  if [ -f "$EGRESS_ENV" ]; then cp -p "$EGRESS_ENV" "$backup/egress.conf"; fi

  # 替换/daemon-reload 失败也要走恢复。用 && 串联：guard 里 errexit 被
  # 忽略，只有显式短路才能保证任何一步失败都进 restore。
  if ! {
    mv -f "$stage/mihomo" "$EGRESS_DIR/mihomo" \
      && mv -f "$stage/geosite.dat" "$EGRESS_DIR/geosite.dat" \
      && mv -f "$stage/config.yaml" "$EGRESS_DIR/config.yaml" \
      && mv -f "$stage/version" "$EGRESS_DIR/version" \
      && mv -f "$stage/mihomo.service" "$EGRESS_UNIT" \
      && install -d -o root -g root -m 755 "$PORTAL_DROPIN_DIR" \
      && mv -f "$stage/portal-egress.conf" "$PORTAL_DROPIN_DIR/egress.conf" \
      && mv -f "$stage/egress.conf" "$EGRESS_ENV" \
      && rm -rf -- "$stage" \
      && systemctl daemon-reload
  }; then
    restore_egress "$backup"
    die "egress install failed while replacing files; restored the previous install"
  fi

  if ! systemctl enable mihomo >/dev/null 2>&1; then
    echo "warning: could not enable mihomo; it will not start on boot" >&2
  fi
  if systemctl restart mihomo; then
    local _
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      if systemctl is-active --quiet mihomo; then healthy=1; break; fi
      sleep 1
    done
  fi
  if [ "$healthy" != 1 ]; then
    restore_egress "$backup"
    die "mihomo failed to start with the new egress config; restored the previous install"
  fi
  rm -rf -- "$backup"
  echo "egress proxy $(tr -d '\n' < "$EGRESS_DIR/version")"
}

prune_releases() {
  local keep=0 dir current
  # Newest first; always keep the current target even if it is old.
  current="$(readlink -f "$ROOT/current" 2>/dev/null || true)"
  current="${current%/}"
  while read -r dir; do
    dir="${dir%/}"
    [ -n "$dir" ] || continue
    if [ "$dir" = "$current" ]; then continue; fi
    keep=$((keep + 1))
    if [ "$keep" -gt "$KEEP_RELEASES" ]; then
      case "$dir" in
        "$ROOT"/releases/[0-9a-f]*) rm -rf -- "$dir" ;;
      esac
    fi
  done < <(ls -1dt "$ROOT"/releases/*/ 2>/dev/null || true)
}

deploy() {
  local sha=$1 incoming tmp port
  valid_sha "$sha" || die "invalid commit sha '$sha'"
  incoming="$ROOT/incoming/$sha"
  [ -d "$incoming" ] && [ ! -L "$incoming" ] \
    || die "missing $incoming (the workflow uploads it before deploy)"
  for f in portal.jar web-src.tar.gz portal.env; do
    [ -f "$incoming/$f" ] && [ ! -L "$incoming/$f" ] \
      || die "missing or symlinked $incoming/$f"
  done

  port="$(sed -n 's/^MOSS_PORTAL_PORT="\{0,1\}\([0-9][0-9]*\)"\{0,1\}$/\1/p' \
    "$incoming/portal.env" | head -1)"
  [ -n "$port" ] || die "portal.env has no MOSS_PORTAL_PORT"
  G_INCOMING="$incoming"
  require_nginx_matches "$incoming/portal.env"
  rm -rf "$ROOT"/releases/.*.tmp.* 2>/dev/null || true
  tmp="$ROOT/releases/.$sha.tmp.$$"
  G_TMP="$tmp"
  install -d -o root -g root -m 755 "$tmp"
  install -m 644 -o root -g root "$incoming/portal.jar" "$tmp/portal.jar"
  install -d -o root -g root -m 755 "$tmp/web"
  tar -xzf "$incoming/web-src.tar.gz" -C "$tmp/web" --no-same-owner --no-same-permissions
  [ -f "$tmp/web/src/install-profile.mjs" ] \
    || die "web-src.tar.gz did not contain web/src/install-profile.mjs"
  chown -R root:root "$tmp/web"

  require_profile_dependencies "$tmp/web/src"
  refresh_profile "$tmp/web/src"
  install_egress "$incoming"

  if [ -e "$ROOT/releases/$sha" ] || [ -L "$ROOT/releases/$sha" ]; then
    [ -L "$ROOT/releases/$sha" ] && die "refusing symlink at $ROOT/releases/$sha"
    rm -rf -- "$ROOT/releases/$sha"
  fi
  mv -T "$tmp" "$ROOT/releases/$sha"
  G_TMP=""

  if [ -L "$ROOT/current" ]; then
    G_OLD_SHA="$(basename "$(readlink -f "$ROOT/current")")"
  elif [ -e "$ROOT/current" ]; then
    die "$ROOT/current exists but is not a symlink"
  fi

  G_SWITCHED=1
  if [ -f "$ENV_FILE" ]; then
    cp -p "$ENV_FILE" "$ENV_FILE.prev"
  else
    rm -f "$ENV_FILE.prev"
  fi
  install -m 600 -o root -g root "$incoming/portal.env" "$ENV_FILE"
  ln -sfn "releases/$sha" "$ROOT/.current.tmp"
  mv -Tf "$ROOT/.current.tmp" "$ROOT/current"

  systemctl restart "$UNIT"
  if ! wait_health "$port"; then
    die "$UNIT did not serve /portal.css on port $port within ${HEALTH_SECONDS}s"
  fi
  if ! check_redirect "$port"; then
    die "$UNIT serves /portal.css but /portal does not redirect to Grand Theory"
  fi

  G_DEPLOY_OK=1
  prune_releases
  echo "production release $sha ready (port $port, previous ${G_OLD_SHA:-none})"
}

status() {
  local sha port state
  sha="$(basename "$(readlink -f "$ROOT/current" 2>/dev/null || echo '')")"
  state="$(systemctl is-active "$UNIT" 2>/dev/null || true)"
  port="$(env_port)" || port=""
  echo "current: ${sha:-none}"
  echo "unit:    ${state:-unknown}"
  echo "port:    ${port:-unknown}"
  if [ -n "$port" ]; then
    echo "http:    $(curl -s -o /dev/null -w '%{http_code}' --max-time 3 \
      "http://127.0.0.1:$port/portal.css" 2>/dev/null || true)"
  fi
}

[ "$(id -u)" = 0 ] || die "run as root"

case "${1:-}" in
  deploy) [ "$#" -eq 2 ] || die "usage: moss-online.sh deploy <sha>" ;;
  status) [ "$#" -eq 1 ] || die "usage: moss-online.sh status" ;;
  *) die "usage: moss-online.sh deploy <sha> | status" ;;
esac

if [ "$1" = deploy ]; then
  exec 9>"$LOCK"
  flock -w 300 9 || die "another deploy is still running"
  trap cleanup EXIT
  deploy "$2"
else
  status
fi
