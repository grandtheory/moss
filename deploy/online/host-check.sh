#!/usr/bin/env bash
# Check the production host before a deploy. Prints one line per item and
# exits non-zero if anything required is missing.
#
#   sudo deploy/online/host-check.sh
#
# The deploy passes MOSS_DSH_PROFILE. Certificate paths are read from the
# generated nginx site, so primary/legacy role swaps need no extra variables.
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }

ROOT=/srv/moss/prod
STORAGE="$ROOT/storage"
OPT=/opt/moss/prod
DSH_HOME="$OPT/dsh-home"
ENV_FILE=/etc/moss/prod/portal.env
EGRESS_DIR="$OPT/egress"
EGRESS_ENV=/etc/moss/prod/egress.conf
EGRESS_DROPIN=/etc/systemd/system/moss-portal.service.d/egress.conf
PROFILE="${MOSS_DSH_PROFILE:-moss-web}"
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

missing=0
ok() { printf 'ok   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*" >&2; missing=$((missing + 1)); }
warn() { printf 'warn %s\n' "$*"; }

need_cmd() {
  if command -v "$1" >/dev/null 2>&1; then ok "command $1"; else bad "command $1 is missing"; fi
}

for cmd in java node dsh pnpm nginx curl rsync sha256sum ss flock systemctl \
           setpriv chown runuser setsid cmp mktemp tar openssl skmr; do
  need_cmd "$cmd"
done

DSH_VERSION=0.2.3-alpha.3
# Validate the binary the Host actually runs (SERVICE_PATH), not root's PATH.
if PATH="$SERVICE_PATH" command -v dsh >/dev/null 2>&1; then
  dsh_version="$(PATH="$SERVICE_PATH" dsh --version 2>/dev/null | head -n 1 || true)"
  case "$dsh_version" in
    *"$DSH_VERSION"*) ok "dsh $dsh_version" ;;
    *) bad "dsh version is '${dsh_version:-unknown}', expected $DSH_VERSION (profile deps are pinned to it)" ;;
  esac
fi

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
      'cd / && command -v java >/dev/null && command -v node >/dev/null && command -v dsh >/dev/null && command -v pnpm >/dev/null && command -v skmr >/dev/null'; then
    ok "java, node, dsh, pnpm and skmr are on the moss service PATH"
  else
    bad "java, node, dsh, pnpm or skmr is not reachable by user moss with PATH=$SERVICE_PATH"
  fi
fi

if [ -x /usr/local/sbin/skmr ] && [ -x /usr/local/bin/skmr ]; then
  ok "skmr wrapper and binary are installed"
else
  bad "skmr wrapper /usr/local/sbin/skmr or binary /usr/local/bin/skmr is missing (re-run bootstrap.sh)"
fi

# The model-facing bash tool starts with a minimal environment; bash's default
# PATH must resolve skmr to the wrapper, not the raw binary.
model_skmr="$(env -i /bin/bash -c 'command -v skmr' 2>/dev/null || true)"
if [ "$model_skmr" = "/usr/local/sbin/skmr" ]; then
  ok "model shell resolves skmr to the wrapper"
else
  bad "model shell resolves skmr to '${model_skmr:-nothing}'; expected /usr/local/sbin/skmr"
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
         "$DSH_HOME/profiles" "$OPT/dsh-root" /etc/moss/prod \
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
elif [ "$(stat -c '%U:%G %a' "$STORAGE" 2>/dev/null)" = "moss:moss 755" ]; then
  ok "$STORAGE is moss:moss 0755"
else
  bad "$STORAGE must be moss:moss 0755 (re-run bootstrap.sh before deploying the new jar)"
fi

# Egress is installed by the deploy (not bootstrap); before the first migration
# it is absent, so this block only becomes strict once a version marker exists.
if [ -f "$EGRESS_DIR/version" ]; then
  want="$(tr -d '\n' < "$EGRESS_DIR/version")"
  want="${want#mihomo }"
  if [ -x "$EGRESS_DIR/mihomo" ]; then
    # Match the version as a substring; the `mihomo -v` line layout is upstream-owned.
    out="$("$EGRESS_DIR/mihomo" -v 2>/dev/null || true)"
    if printf '%s\n' "$out" \
        | awk -v v="$want" 'index($0, v) { found = 1 } END { exit found ? 0 : 1 }'; then
      ok "mihomo $want"
    else
      first="${out%%$'\n'*}"
      bad "mihomo is '${first:-unknown}', expected $want (re-run the deploy)"
    fi
  else
    bad "$EGRESS_DIR/mihomo is missing (re-run the deploy)"
  fi
  for port in 7890 7891 7892; do
    if ss -ltn 2>/dev/null | grep -q "127.0.0.1:$port"; then
      ok "egress listener 127.0.0.1:$port"
    else
      bad "egress listener 127.0.0.1:$port is not listening"
    fi
  done
  for f in "$EGRESS_DIR/config.yaml" "$EGRESS_ENV"; do
    if [ "$(stat -c '%U:%G %a' "$f" 2>/dev/null)" = "root:root 600" ]; then
      ok "$f is root:root 0600"
    else
      bad "$f must be root:root 0600"
    fi
  done
  if [ -f "$EGRESS_DROPIN" ]; then
    ok "portal egress drop-in"
  else
    bad "$EGRESS_DROPIN is missing (re-run the deploy)"
  fi
  if systemctl is-active --quiet mihomo; then
    ok "mihomo is running"
  else
    bad "mihomo is not running (journalctl -u mihomo)"
  fi
else
  printf 'note %s\n' "egress proxy is not installed yet (the deploy installs it)"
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
# pnpm 11+ ignores package.json#pnpm, so a missing workspace override silently
# installs 0.3.0 prereleases that the 0.2.3 Host cannot drive. Check the
# version visualize will actually import, not just the config file.
tools_pkg="$profile_dir/node_modules/@deepseek-ai/dsh-tools/package.json"
if [ -f "$tools_pkg" ]; then
  tools_version="$(node -p "require('$tools_pkg').version" 2>/dev/null || true)"
  if [ "$tools_version" = "$DSH_VERSION" ]; then
    ok "profile dsh-tools is $DSH_VERSION"
  else
    bad "profile dsh-tools is '${tools_version:-unknown}', expected $DSH_VERSION (pnpm overrides missing; re-run bootstrap.sh)"
  fi
  visualize_dir="$profile_dir/node_modules/@nagi-ovo/dsh-visualize"
  if [ -d "$visualize_dir" ]; then
    visualize_tools="$(node -e "const p = require.resolve('@deepseek-ai/dsh-tools/package.json', { paths: ['$visualize_dir'] }); process.stdout.write(require(p).version)" 2>/dev/null || true)"
    if [ "$visualize_tools" = "$DSH_VERSION" ]; then
      ok "visualize resolves dsh-tools to $DSH_VERSION"
    else
      bad "visualize resolves dsh-tools to '${visualize_tools:-unknown}', expected $DSH_VERSION (duplicate or stale install; re-run bootstrap.sh)"
    fi
  else
    bad "profile has no @nagi-ovo/dsh-visualize install (re-run bootstrap.sh)"
  fi
else
  bad "profile has no @deepseek-ai/dsh-tools install (re-run bootstrap.sh)"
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

  # Host memory limits (ADR 0037) need a delegated, process-free unit root
  # cgroup plus OOMPolicy=continue; a unit installed without them would either
  # fail every Host start (fail-closed) or restart the portal on a child OOM.
  delegate="$(systemctl show -p Delegate --value moss-portal.service 2>/dev/null || true)"
  subgroup="$(systemctl show -p DelegateSubgroup --value moss-portal.service 2>/dev/null || true)"
  oom_policy="$(systemctl show -p OOMPolicy --value moss-portal.service 2>/dev/null || true)"
  protect_cg="$(systemctl show -p ProtectControlGroups --value moss-portal.service 2>/dev/null || true)"
  mem_high="$(systemctl show -p MemoryHigh --value moss-portal.service 2>/dev/null || true)"
  mem_max="$(systemctl show -p MemoryMax --value moss-portal.service 2>/dev/null || true)"
  mem_swap_max="$(systemctl show -p MemorySwapMax --value moss-portal.service 2>/dev/null || true)"
  unit_env="$(systemctl show -p Environment --value moss-portal.service 2>/dev/null || true)"
  cgroup_problems=""
  [ "$delegate" = "yes" ] || cgroup_problems="$cgroup_problems Delegate=$delegate"
  [ "$subgroup" = "init.scope" ] || cgroup_problems="$cgroup_problems DelegateSubgroup=$subgroup"
  [ "$oom_policy" = "continue" ] || cgroup_problems="$cgroup_problems OOMPolicy=$oom_policy"
  [ "$protect_cg" = "no" ] || cgroup_problems="$cgroup_problems ProtectControlGroups=$protect_cg"
  for pair in "MemoryHigh:$mem_high" "MemoryMax:$mem_max" "MemorySwapMax:$mem_swap_max"; do
    key="${pair%%:*}"
    val="${pair#*:}"
    if ! [[ "$val" =~ ^[0-9]+$ ]] || [ "$val" -le 0 ]; then
      cgroup_problems="$cgroup_problems $key=${val:-<empty>}"
    fi
  done
  if [[ "$mem_high" =~ ^[0-9]+$ ]] && [[ "$mem_max" =~ ^[0-9]+$ ]] \
      && [ "$mem_high" -ne "$mem_max" ]; then
    cgroup_problems="$cgroup_problems MemoryHigh!=MemoryMax (no soft-throttle band)"
  fi
  env_value() {
    local key="$1" value
    if [ -f "$ENV_FILE" ] && grep -q "^$key=" "$ENV_FILE"; then
      value="$(sed -n "s/^$key=//p" "$ENV_FILE" | tail -1 | sed -e 's/^"//' -e 's/"$//')"
    else
      value="$(printf '%s\n' "$unit_env" | tr ' ' '\n' \
        | sed -n "s/^$key=//p" | head -1 | sed -e 's/^"//' -e 's/"$//')"
    fi
    printf '%s' "$value"
  }
  size_bytes() {
    local value="$1" digits unit factor number max
    [[ "$value" =~ ^([0-9]+)([KkMmGg]?)$ ]] || return 1
    digits="${BASH_REMATCH[1]}"
    unit="${BASH_REMATCH[2]}"
    while [ "${digits#0}" != "$digits" ]; do
      digits="${digits#0}"
    done
    [ -n "$digits" ] || return 1
    if [ "${#digits}" -gt 19 ]; then
      return 1
    fi
    if [ "${#digits}" -eq 19 ] && [[ "$digits" > "9223372036854775807" ]]; then
      return 1
    fi
    number=$((10#$digits))
    case "$unit" in
      K|k) factor=1024 ;;
      M|m) factor=$((1024 * 1024)) ;;
      G|g) factor=$((1024 * 1024 * 1024)) ;;
      *) factor=1 ;;
    esac
    max=9223372036854775807
    if [ "$number" -gt $((max / factor)) ]; then
      return 1
    fi
    printf '%s' $((number * factor))
  }
  cg_root="$(env_value MOSS_HOST_CGROUP_ROOT)"
  if [ "$cg_root" != "/sys/fs/cgroup/system.slice/moss-portal.service" ]; then
    cgroup_problems="$cgroup_problems MOSS_HOST_CGROUP_ROOT=${cg_root:-<empty>}"
  fi
  for key in MOSS_HOST_MEMORY_HIGH MOSS_HOST_MEMORY_MAX MOSS_HOST_MEMORY_SWAP_MAX; do
    val="$(env_value "$key")"
    if ! size_bytes "$val" >/dev/null 2>&1; then
      cgroup_problems="$cgroup_problems invalid-$key=${val:-<empty>}"
    fi
  done
  env_high="$(size_bytes "$(env_value MOSS_HOST_MEMORY_HIGH)" 2>/dev/null || true)"
  env_max="$(size_bytes "$(env_value MOSS_HOST_MEMORY_MAX)" 2>/dev/null || true)"
  if [ -n "$env_high" ] && [ -n "$env_max" ] && [ "$env_high" -ne "$env_max" ]; then
    cgroup_problems="$cgroup_problems MOSS_HOST_MEMORY_HIGH!=MAX (re-run bootstrap.sh or remove the portal.env override)"
  fi
  if [ -z "$cgroup_problems" ] \
      && [ -r /sys/fs/cgroup/cgroup.controllers ] \
      && grep -qw memory /sys/fs/cgroup/cgroup.controllers; then
    ok "moss-portal.service has Host cgroup memory limits"
  else
    if ! grep -qw memory /sys/fs/cgroup/cgroup.controllers 2>/dev/null; then
      cgroup_problems="$cgroup_problems cgroup-v2-memory-controller-missing"
    fi
    bad "moss-portal.service memory-limit settings incomplete:$cgroup_problems (re-run bootstrap.sh)"
  fi
  # The unit file updates on bootstrap, but the running portal only picks the
  # new Environment up on restart; warn so a bootstrap without deploy/restart
  # is not mistaken for an applied change.
  if systemctl is-active --quiet moss-portal.service 2>/dev/null; then
    main_pid="$(systemctl show -p MainPID --value moss-portal.service 2>/dev/null || true)"
    if [ -n "$main_pid" ] && [ "$main_pid" -ge 1 ] 2>/dev/null \
        && [ -r "/proc/$main_pid/environ" ]; then
      env_diff=""
      for key in MOSS_HOST_CGROUP_ROOT MOSS_HOST_MEMORY_HIGH \
                 MOSS_HOST_MEMORY_MAX MOSS_HOST_MEMORY_SWAP_MAX; do
        want="$(env_value "$key")"
        got="$(tr '\0' '\n' < "/proc/$main_pid/environ" 2>/dev/null \
               | sed -n "s/^$key=//p" | head -n1 || true)"
        if [ "$key" != "MOSS_HOST_CGROUP_ROOT" ]; then
          want="$(size_bytes "$want" 2>/dev/null || true)"
          got="$(size_bytes "$got" 2>/dev/null || true)"
        fi
        if [ "$want" != "$got" ]; then
          env_diff="$env_diff $key(running=${got:-unset},effective=${want:-unset})"
        fi
      done
      if [ -n "$env_diff" ]; then
        warn "running portal env differs from the effective settings:$env_diff; restart moss-portal.service (or deploy) so the new limits take effect"
      fi
    fi
  fi
fi

# nginx and portal.env are rendered from different places; a port mismatch
# would pass the loopback health check and fail on the public URL. The hostname
# itself is checked against the generated site by the deploy, which has the
# incoming env before it replaces the running one.
if [ -f "$ENV_FILE" ] && [ -s "$ENV_FILE" ]; then
  env_port="$(sed -n 's/^MOSS_PORTAL_PORT="\{0,1\}\([0-9][0-9]*\)"\{0,1\}$/\1/p' \
    "$ENV_FILE" | head -1)"
  if [ -n "$env_port" ]; then
    if grep -Eq "proxy_pass http://127\\.0\\.0\\.1:$env_port;" \
        /etc/nginx/conf.d/moss-prod.conf 2>/dev/null; then
      ok "nginx proxies to portal env port $env_port"
    else
      bad "nginx does not proxy to MOSS_PORTAL_PORT=$env_port (re-run bootstrap.sh with MOSS_PROD_PORT=$env_port)"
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

# Every 443 server block must present a readable certificate covering its own
# server_name. Reading them from the generated site keeps this correct across
# primary/legacy role swaps and across certificate directories.
tls_blocks="$(awk '
  /^[[:space:]]*server[[:space:]]*\{/ { inblk = 1; depth = 1; sn = ""; cert = ""; next }
  inblk {
    line = $0
    if (line ~ /^[[:space:]]*server_name[[:space:]]/) {
      n = split(line, a, " ")
      for (i = 2; i <= n; i++) { gsub(/;/, "", a[i]); if (sn == "" && a[i] != "") sn = a[i] }
    }
    if (line ~ /^[[:space:]]*ssl_certificate[[:space:]]/) {
      n = split(line, a, " ")
      for (i = 2; i <= n; i++) { gsub(/;/, "", a[i]); if (cert == "" && a[i] != "") cert = a[i] }
    }
    opened = gsub(/\{/, "{", line)
    closed = gsub(/\}/, "}", line)
    depth += opened - closed
    if (depth <= 0) {
      if (sn != "" && cert != "") print sn "\t" cert
      inblk = 0
    }
  }' /etc/nginx/conf.d/moss-prod.conf 2>/dev/null || true)"
tls_count=0
while IFS=$'\t' read -r tls_host tls_cert; do
  [ -n "$tls_host" ] || continue
  tls_count=$((tls_count + 1))
  if [ ! -r "$tls_cert" ]; then
    bad "TLS certificate for $tls_host is missing or unreadable ($tls_cert)"
    continue
  fi
  ok "TLS certificate for $tls_host: $tls_cert"
  if ! openssl x509 -help 2>&1 | grep -q -- '-checkhost'; then
    ok "TLS hostname check skipped (openssl lacks -checkhost)"
  elif openssl x509 -in "$tls_cert" -noout -checkhost "$tls_host" >/dev/null 2>&1; then
    ok "TLS certificate covers $tls_host"
  else
    bad "TLS certificate $tls_cert does not cover $tls_host"
  fi
done <<< "$tls_blocks"
if [ "$tls_count" -eq 0 ]; then
  bad "no TLS server block with server_name and ssl_certificate in /etc/nginx/conf.d/moss-prod.conf (re-run bootstrap.sh)"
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
if PATH="$SERVICE_PATH" command -v dsh >/dev/null 2>&1; then ok "dsh present"; fi

if systemctl is-active --quiet nginx; then ok "nginx is running"; else bad "nginx is not running"; fi
if nginx -t >/dev/null 2>&1; then ok "nginx configuration"; else bad "nginx -t failed"; fi

if [ "$missing" -ne 0 ]; then
  echo "$missing required item(s) missing" >&2
  exit 1
fi
echo "host check passed"
