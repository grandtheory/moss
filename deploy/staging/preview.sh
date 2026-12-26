#!/usr/bin/env bash
# One isolated Moss staging instance on the shared pre-release host.
#
#   moss-preview.sh deploy <id> <sha> <base-domain> <https-port> <cert> <key>
#   moss-preview.sh destroy <id>
#   moss-preview.sh list
#   moss-preview.sh cleanup [days]
#
# **A preview is not a stable release.** Each id owns a directory under
# /srv/moss/staging/instances, one port in 18500-18599, one nginx include under
# /etc/nginx/conf.d/moss-previews, and one or two transient systemd units named
# moss-preview-<id>-<generation>. Nothing here writes under SkillMaster's
# /opt/skillmaster, /etc/skillmaster or /srv/skillmaster.
#
# **Blue/green by generation.** Every generation gets its own jar, web assets
# and environment file. A redeploy starts a new unit on a new port, waits for
# it to become healthy and only then rewrites the nginx include and stops the
# old generation. A failed deploy leaves every old-generation file untouched.
#
# Run as root on the pre-release host.
set -euo pipefail
shopt -s nullglob

ROOT=/srv/moss/staging/instances
ENV_DIR=/etc/moss/staging/previews
NGINX_DIR=/etc/nginx/conf.d/moss-previews
NGINX_BASE=/etc/nginx/conf.d/moss-previews.conf
TEMPLATE=/opt/moss/staging/template/dsh-home
MAX_INSTANCES="${MOSS_PREVIEW_MAX:-4}"
MEMORY_MAX="${MOSS_PREVIEW_MEMORY:-1200M}"
PORT_MIN=18500
PORT_MAX=18599
HEALTH_SECONDS="${MOSS_PREVIEW_HEALTH_SECONDS:-180}"
UNIT_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
LOCK=/run/lock/moss-preview.lock

# Failure-cleanup state. These are global on purpose: the EXIT trap runs after
# the deploy function's stack is gone, so locals would be unbound there.
G_DEPLOY_OK=0
G_NEW_UNIT=""
G_INCLUDE_WRITTEN=0
G_OLD_INCLUDE=""
G_HAD_INSTANCE=0
G_DIR=""
G_ENV=""
G_WEB=""
G_JAR=""
G_INCOMING=""

die() { echo "moss-preview: $*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || die "run as root"
umask 077

valid_id() { [[ "$1" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]]; }
valid_sha() { [[ "$1" =~ ^[0-9a-f]{40}$ ]]; }
valid_domain() { [[ "$1" =~ ^[a-z0-9][a-z0-9.-]*[a-z0-9]$ ]] \
  && ! printf '%s' "$1" | grep -q '\.\.'; }
valid_port() {
  [[ "$1" =~ ^[0-9]{1,5}$ ]] || return 1
  [ "$1" -ge 1 ] && [ "$1" -le 65535 ]
}
valid_path() {
  [[ "$1" =~ ^/[A-Za-z0-9._/-]+$ ]] || return 1
  ! printf '%s' "$1" | grep -Eq '(^|/)\.\.(/|$)'
}

instance_dir() { printf '%s/%s' "$ROOT" "$1"; }
env_file() { printf '%s/%s-%s.env' "$ENV_DIR" "$1" "$2"; }
nginx_file() { printf '%s/%s.conf' "$NGINX_DIR" "$1"; }

# Only units of this exact id: the generation suffix must be digits. This keeps
# id "t5" from matching another instance called "t5-abc".
units_for() {
  systemctl list-units --full --plain --all --no-legend 'moss-preview-*' 2>/dev/null \
    | awk '{print $1}' \
    | grep -E "^moss-preview-$1-[0-9]+\.service$" || true
}

running_units_for() {
  systemctl list-units --full --plain --state=running --no-legend 'moss-preview-*' 2>/dev/null \
    | awk '{print $1}' \
    | grep -E "^moss-preview-$1-[0-9]+\.service$" || true
}

# Active or transitioning units. `--state=running` misses deactivating ones;
# `list-units --all` can briefly show already-stopped units awaiting GC.
live_units_for() {
  systemctl list-units --full --plain --state=active,activating,deactivating --no-legend 'moss-preview-*' 2>/dev/null \
    | awk '{print $1}' \
    | grep -E "^moss-preview-$1-[0-9]+\.service$" || true
}

count_instances_except() {
  find "$ROOT" -mindepth 1 -maxdepth 1 -type d ! -name "$1" 2>/dev/null \
    | wc -l | tr -d ' '
}

take_lock() {
  case "${1:-}" in
    deploy|destroy|cleanup)
      exec 9>"$LOCK"
      flock -w 300 9 || die "another instance operation is still running" ;;
  esac
}

port_in_use() {
  ss -Hltn 2>/dev/null | awk '{print $4}' | grep -Eq ":$1$"
}

pick_port() {
  local p
  for p in $(seq "$PORT_MIN" "$PORT_MAX"); do
    if ! port_in_use "$p"; then
      printf '%s' "$p"
      return 0
    fi
  done
  return 1
}

wait_health() {
  local port=$1 deadline=$((SECONDS + HEALTH_SECONDS))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if curl -fsS --max-time 2 "http://127.0.0.1:$port/portal.css" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  return 1
}

cleanup_failure() {
  local status=$?
  if [ "${G_DEPLOY_OK:-0}" = 1 ]; then
    # Committed: no rollback, but the /tmp include backup is now garbage.
    if [ -n "${G_OLD_INCLUDE:-}" ]; then rm -f "$G_OLD_INCLUDE"; fi
    return "$status"
  fi
  if [ -n "${G_NEW_UNIT:-}" ]; then
    systemctl stop "$G_NEW_UNIT" >/dev/null 2>&1 || true
  fi
  if [ "${G_INCLUDE_WRITTEN:-0}" = 1 ]; then
    if [ -n "${G_OLD_INCLUDE:-}" ]; then
      mv -f "$G_OLD_INCLUDE" "$(nginx_file "$(basename "${G_DIR:-unknown}")")" || true
    else
      rm -f "$(nginx_file "$(basename "${G_DIR:-unknown}")")"
    fi
    if ! nginx -t >/dev/null 2>&1; then
      echo "moss-preview: nginx -t failed while restoring $G_DIR" >&2
    elif ! systemctl reload nginx >/dev/null 2>&1; then
      echo "moss-preview: nginx reload failed while restoring $G_DIR" >&2
    fi
  fi
  if [ -n "${G_OLD_INCLUDE:-}" ] && [ "${G_INCLUDE_WRITTEN:-0}" = 0 ]; then
    rm -f "$G_OLD_INCLUDE"
  fi
  if [ -n "${G_ENV:-}" ]; then rm -f "$G_ENV"; fi
  if [ -n "${G_JAR:-}" ]; then rm -f "$G_JAR"; fi
  if [ -n "${G_INCOMING:-}" ]; then rm -f "$G_INCOMING"; fi
  if [ -n "${G_WEB:-}" ]; then rm -rf "$G_WEB"; fi
  if [ -n "${G_DIR:-}" ]; then rm -f "$G_DIR/instance.env"; fi
  if [ -n "${G_DIR:-}" ]; then rm -f "$G_DIR"/.meta.*; fi
  if [ "${G_HAD_INSTANCE:-0}" = 0 ] && [ -n "${G_DIR:-}" ]; then rm -rf "$G_DIR"; fi
  return "$status"
}

write_nginx() {
  local id=$1 port=$2 domain=$3 https_port=$4 cert=$5 key=$6 tmp domain_re
  domain_re="${domain//./\\.}"
  tmp="$NGINX_DIR/.$id.conf.tmp"
  cat > "$tmp" <<EOF
# Generated by moss-preview.sh for $id. Do not edit by hand.
upstream moss_preview_${id} {
    server 127.0.0.1:$port;
    keepalive 4;
}

server {
    listen $https_port ssl http2;
    server_name moss-$id.$domain ~^node-[a-z0-9-]+-$id\\.$domain_re\$;

    ssl_certificate     $cert;
    ssl_certificate_key $key;
    ssl_protocols       TLSv1.2 TLSv1.3;

    client_max_body_size 64m;
    add_header X-Robots-Tag "noindex" always;

    location / {
        proxy_pass http://moss_preview_${id};
        proxy_http_version 1.1;
        proxy_set_header Host              \$host;
        proxy_set_header X-Forwarded-For   \$remote_addr;
        proxy_set_header X-Forwarded-Proto \$scheme;
        proxy_set_header Upgrade           \$http_upgrade;
        proxy_set_header Connection        \$moss_connection_upgrade;
        proxy_read_timeout 3600s;
        proxy_buffering    off;
    }
}
EOF
  mv -f "$tmp" "$(nginx_file "$id")"
}

install_unit() {
  local id=$1 gen=$2 port=$3 dir=$4 env=$5 jar=$6 java=$7
  systemd-run \
    --unit="moss-preview-$id-$gen" \
    --collect \
    --uid=moss --gid=moss \
    --property=WorkingDirectory="$dir/work" \
    --property=MemoryMax="$MEMORY_MAX" \
    --property="Environment=PATH=$UNIT_PATH" \
    --property=EnvironmentFile="$env" \
    --property=Environment=MOSS_PORTAL_PORT="$port" \
    "$java" -jar "$jar" >/dev/null
}

remove_old_generations() {
  local id=$1 keep_unit=$2 dir=$3 keep_web=$4 keep_jar=$5 keep_env=$6
  local unit remaining f d
  while read -r unit; do
    [ -n "$unit" ] || continue
    [ "$unit" = "$keep_unit" ] && continue
    if ! systemctl stop "$unit" >/dev/null 2>&1; then
      echo "moss-preview: could not stop $unit" >&2
    fi
  done < <(units_for "$id")
  # If any old unit survives, keep every old-generation file: deleting the
  # materials under a still-running process breaks it.
  remaining="$(live_units_for "$id" | grep -vx "$keep_unit" || true)"
  if [ -n "$remaining" ]; then
    echo "moss-preview: old generation still present ($remaining); keeping old files" >&2
    rm -f "$dir"/incoming-*.jar
    return 0
  fi
  for d in "$dir"/web-[0-9]*; do
    [[ "$d" =~ /web-[0-9]+$ ]] || continue
    [ "$d" = "$keep_web" ] || rm -rf "$d"
  done
  for f in "$dir"/app-*.jar; do [ "$f" = "$keep_jar" ] || rm -f "$f"; done
  rm -f "$dir"/incoming-*.jar "$dir"/.meta.*
  for f in "$ENV_DIR/$id-"*.env; do
    [[ "$f" =~ /$id-[0-9]+\.env$ ]] || continue
    [ "$f" = "$keep_env" ] || rm -f "$f"
  done
}

# Stage a metadata file next to its target and print the temp path. All four
# files are staged before any is renamed, so a disk-full failure leaves the
# previous metadata untouched.
stage_meta() {
  local file=$1 value=$2 tmp
  [ ! -L "$file" ] || die "refusing symlink at $file"
  [ ! -d "$file" ] || die "refusing directory at $file"
  tmp="$(mktemp "$(dirname "$file")/.meta.XXXXXX")"
  printf '%s\n' "$value" > "$tmp"
  chown root:root "$tmp"
  chmod 600 "$tmp"
  printf '%s' "$tmp"
}

deploy() {
  local id=$1 sha=$2 domain=$3 https_port=$4 cert=$5 key=$6
  local dir env gen unit port java_bin incoming tarball

  valid_id "$id" || die "invalid instance id '$id'"
  valid_sha "$sha" || die "invalid commit sha '$sha'"

  dir="$(instance_dir "$id")"
  # The instance directory is root-owned (see bootstrap.sh); a symlink there
  # would let a moss-owned process redirect root writes to /etc.
  [ ! -L "$dir" ] || die "refusing symlink instance directory $dir"
  gen="$(date -u +%s)"
  env="$(env_file "$id" "$gen")"
  G_DIR="$dir"; G_ENV="$env"; G_WEB="$dir/web-$gen"; G_JAR="$dir/app-$gen.jar"
  G_INCOMING="$dir/incoming-$sha.jar"
  rm -f "$dir"/.meta.*
  G_HAD_INSTANCE=0
  if [ -f "$dir/created-at" ] || [ -f "$dir/port" ] \
      || [ -f "$(nginx_file "$id")" ] || [ -n "$(units_for "$id")" ]; then
    G_HAD_INSTANCE=1
  fi
  trap cleanup_failure EXIT

  valid_domain "$domain" || die "invalid base domain '$domain'"
  valid_port "$https_port" || die "invalid https port '$https_port'"
  valid_path "$cert" || die "invalid certificate path '$cert'"
  valid_path "$key" || die "invalid certificate key path '$key'"
  [ -f "$cert" ] && [ -r "$cert" ] || die "certificate not readable: $cert"
  [ -f "$key" ] && [ -r "$key" ] || die "certificate key not readable: $key"
  [ -f "$NGINX_BASE" ] || die "missing $NGINX_BASE (run bootstrap.sh)"
  [ -d "$TEMPLATE/profiles" ] || die "missing DSH template $TEMPLATE (see deploy/staging/README.md)"
  command -v runuser >/dev/null || die "runuser is not installed"

  incoming="$G_INCOMING"
  tarball="$dir/web-src.tar.gz"
  [ -f "$incoming" ] && [ ! -L "$incoming" ] \
    || die "missing $incoming — the workflow uploads it before deploy"
  [ -f "$tarball" ] && [ ! -L "$tarball" ] \
    || die "missing $tarball — the workflow uploads it before deploy"
  chown root:root "$tarball"
  chmod 644 "$tarball"
  [ -f "$dir/instance.env" ] && [ ! -L "$dir/instance.env" ] \
    || die "missing $dir/instance.env — the workflow renders it"

  if [ -z "$(units_for "$id")" ] \
      && [ "$(count_instances_except "$id")" -ge "$MAX_INSTANCES" ]; then
    die "all $MAX_INSTANCES instance slots are in use; destroy one first"
  fi

  java_bin="$(runuser -u moss -- env -i PATH="$UNIT_PATH" sh -c 'cd / && command -v java' || true)"
  [ -n "$java_bin" ] || die "java is not on the moss PATH ($UNIT_PATH)"

  # Materials are generation-scoped. Keep the repository layout
  # `<moduleRoot>/web/src/...` because DshWebHost resolves exactly that.
  rm -rf "$G_WEB"
  install -d -o root -g root -m 755 "$G_WEB"
  install -d -o moss -g moss -m 750 "$G_WEB/web"
  runuser -u moss -- tar --no-same-owner --no-same-permissions \
    -xzf "$tarball" -C "$G_WEB/web"
  [ -f "$G_WEB/web/src/install-profile.mjs" ] \
    || die "web-src.tar.gz did not contain web/src/install-profile.mjs"
  mv -f "$incoming" "$G_JAR"
  [ ! -L "$G_JAR" ] || die "refusing symlink at $G_JAR"
  chown moss:moss "$G_JAR"
  chmod 600 "$G_JAR"
  # Persistent moss-writable directories. A symlink here would make a later
  # root `install -d`/`cp` follow it; drop it and recreate a real directory.
  for p in "$dir/storage" "$dir/dsh-home" "$dir/work"; do
    if [ -L "$p" ]; then
      echo "moss-preview: removing unexpected symlink $p" >&2
      rm -f "$p"
    fi
  done
  install -d -o moss -g moss -m 700 "$dir/storage" "$dir/dsh-home" "$dir/work"
  if [ -z "$(ls -A "$dir/dsh-home" 2>/dev/null)" ]; then
    # --remove-destination: never write through a pre-planted destination
    # symlink inside the moss-owned dsh-home.
    cp -a --remove-destination "$TEMPLATE/." "$dir/dsh-home/"
    chown -R moss:moss "$dir/dsh-home"
  fi
  install -d -m 700 "$ENV_DIR"
  install -m 600 -o root -g root "$dir/instance.env" "$env"
  rm -f "$dir/instance.env"

  port="$(pick_port)" || die "no free port in $PORT_MIN-$PORT_MAX"
  if ! grep -q '^MOSS_PORTAL_PORT=' "$env"; then
    printf 'MOSS_PORTAL_PORT="%s"\n' "$port" >> "$env"
  else
    sed -i "s|^MOSS_PORTAL_PORT=.*|MOSS_PORTAL_PORT=\"$port\"|" "$env"
  fi
  if ! grep -q '^MOSS_PORTAL_WEB_ROOT=' "$env"; then
    printf 'MOSS_PORTAL_WEB_ROOT="%s"\n' "$G_WEB" >> "$env"
  else
    sed -i "s|^MOSS_PORTAL_WEB_ROOT=.*|MOSS_PORTAL_WEB_ROOT=\"$G_WEB\"|" "$env"
  fi

  if [ -f "$(nginx_file "$id")" ]; then
    G_OLD_INCLUDE="$(mktemp)"
    cp -p "$(nginx_file "$id")" "$G_OLD_INCLUDE"
  fi

  unit="moss-preview-$id-$gen"
  G_NEW_UNIT="$unit"
  if ! install_unit "$id" "$gen" "$port" "$dir" "$env" "$G_JAR" "$java_bin"; then
    die "could not start $unit"
  fi
  if ! wait_health "$port"; then
    die "instance $id did not become healthy on port $port"
  fi

  write_nginx "$id" "$port" "$domain" "$https_port" "$cert" "$key"
  G_INCLUDE_WRITTEN=1
  if ! nginx -t; then
    die "nginx rejected the include for $id"
  fi
  if ! systemctl reload nginx; then
    die "nginx reload failed for $id"
  fi

  # Record the cutover before declaring success. `created-at` is also what the
  # workflow uses to decide the directory is worth keeping; a failure here
  # still rolls back cleanly because the old generation is untouched.
  local tmp_created tmp_port tmp_sha tmp_url url
  tmp_created="$(stage_meta "$dir/created-at" "$(date -u +%s)")"
  tmp_port="$(stage_meta "$dir/port" "$port")"
  tmp_sha="$(stage_meta "$dir/sha" "$sha")"
  url="https://moss-$id.$domain"
  [ "$https_port" = "443" ] || url="$url:$https_port"
  tmp_url="$(stage_meta "$dir/url" "$url")"
  mv -f "$tmp_port" "$dir/port"
  mv -f "$tmp_sha" "$dir/sha"
  mv -f "$tmp_url" "$dir/url"
  mv -f "$tmp_created" "$dir/created-at"

  # Committed: the new generation serves traffic. A later failure must not
  # roll the cutover back; old-generation cleanup is best-effort.
  G_DEPLOY_OK=1
  remove_old_generations "$id" "$unit.service" "$dir" "$G_WEB" "$G_JAR" "$env"
  if [ -n "$G_OLD_INCLUDE" ]; then rm -f "$G_OLD_INCLUDE"; G_OLD_INCLUDE=""; fi

  trap - EXIT
  echo "instance $id ready at $url (port $port, commit $sha)"
}

destroy() {
  local id=$1 dir unit f remaining
  valid_id "$id" || die "invalid instance id '$id'"
  while read -r unit; do
    [ -n "$unit" ] && systemctl stop "$unit" >/dev/null 2>&1 || true
  done < <(units_for "$id")
  remaining="$(live_units_for "$id")"
  if [ -n "$remaining" ]; then
    echo "moss-preview: cannot destroy $id; units still present: $remaining" >&2
    return 1
  fi
  rm -f "$(nginx_file "$id")"
  if nginx -t >/dev/null 2>&1; then
    systemctl reload nginx >/dev/null 2>&1 || true
  else
    echo "moss-preview: nginx -t failed after removing $id; reload skipped" >&2
  fi
  dir="$(instance_dir "$id")"
  rm -rf "$dir"
  for f in "$ENV_DIR/$id-"*.env; do
    [[ "$f" =~ /$id-[0-9]+\.env$ ]] && rm -f "$f"
  done
  echo "instance $id destroyed"
}

list_instances() {
  local d id sha age url unit port
  for d in "$ROOT"/*; do
    [ -d "$d" ] || continue
    id="${d##*/}"
    sha="$(cat "$d/sha" 2>/dev/null || echo '?')"
    port="$(cat "$d/port" 2>/dev/null || echo '?')"
    if [ -f "$d/created-at" ]; then
      age="$(( ($(date -u +%s) - $(cat "$d/created-at")) / 3600 ))h"
    else
      age="?"
    fi
    url="$(cat "$d/url" 2>/dev/null || true)"
    unit="$(running_units_for "$id" | head -n1 || true)"
    printf '%-16s %-10s %-6s %-6s %-6s %s\n' \
      "$id" "${sha:0:7}" "$port" "$age" "${unit:+running}" "$url"
  done
}

cleanup() {
  local days=$1 d id created now failed=0
  [[ "$days" =~ ^[0-9]+$ ]] || die "cleanup days must be a number"
  now=$(date -u +%s)
  for d in "$ROOT"/*; do
    [ -d "$d" ] || continue
    id="${d##*/}"
    valid_id "$id" || { echo "skipping unrecognised $id" >&2; continue; }
    if [ -n "$(running_units_for "$id")" ]; then
      echo "skipping running instance $id"
      continue
    fi
    created="$(cat "$d/created-at" 2>/dev/null || stat -c %Y "$d" 2>/dev/null || echo "$now")"
    if [ $((now - created)) -ge $((days * 86400)) ]; then
      echo "removing instance $id (created $(((now - created) / 3600))h ago)"
      if ! destroy "$id"; then
        echo "moss-preview: could not remove $id; continuing" >&2
        failed=1
      fi
    fi
  done
  return "$failed"
}

case "${1:-}" in
  deploy)
    [ $# -eq 7 ] || { echo "usage: $0 deploy <id> <sha> <base-domain> <https-port> <cert> <key>" >&2; exit 2; }
    take_lock deploy; deploy "$2" "$3" "$4" "$5" "$6" "$7" ;;
  destroy)
    [ $# -eq 2 ] || { echo "usage: $0 destroy <id>" >&2; exit 2; }
    take_lock destroy; destroy "$2" ;;
  list)
    [ $# -eq 1 ] || { echo "usage: $0 list" >&2; exit 2; }
    list_instances ;;
  cleanup)
    [ $# -le 2 ] || { echo "usage: $0 cleanup [days]" >&2; exit 2; }
    take_lock cleanup; cleanup "${2:-3}" ;;
  *)
    echo "usage: $0 deploy <id> <sha> <base-domain> <https-port> <cert> <key> | destroy <id> | list | cleanup [days]" >&2
    exit 2 ;;
esac
