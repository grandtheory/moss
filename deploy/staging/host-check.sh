#!/usr/bin/env bash
# Check the shared pre-release host before a deploy. Prints one line per thing
# it looked at and exits non-zero if anything required is missing.
#
#   sudo deploy/staging/host-check.sh
#
# The deploy passes MOSS_TLS_CERT / MOSS_TLS_KEY / MOSS_DSH_PROFILE from the
# staging environment; the defaults below match the runbook. The shared
# Project Agent profile defaults to moss-poc (override with
# MOSS_PROJECT_AGENT_DSH_PROFILE).
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }

PROFILE="${MOSS_DSH_PROFILE:-moss-web}"
PROJECT_PROFILE="${MOSS_PROJECT_AGENT_DSH_PROFILE:-moss-poc}"
CERT="${MOSS_TLS_CERT:-/etc/moss/tls/fullchain.pem}"
KEY="${MOSS_TLS_KEY:-/etc/moss/tls/privkey.pem}"
SERVICE_PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

missing=0
ok() { printf 'ok   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*" >&2; missing=$((missing + 1)); }

need_cmd() {
  if command -v "$1" >/dev/null 2>&1; then ok "command $1"; else bad "command $1 is missing"; fi
}

for cmd in java node npx dsh nginx curl rsync sha256sum ss flock systemctl systemd-run tar runuser skmr; do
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

# The instance runs as `moss` under systemd's minimal PATH, so root's PATH
# says nothing about whether node/dsh are reachable from the service.
if id moss >/dev/null 2>&1; then
  if runuser -u moss -- env -i PATH="$SERVICE_PATH" sh -c \
      'cd / && command -v java >/dev/null && command -v node >/dev/null && command -v npx >/dev/null && command -v dsh >/dev/null && command -v skmr >/dev/null'; then
    ok "java, node and dsh are on the moss service PATH"
  else
    bad "java, node or dsh is not reachable by user moss with PATH=$SERVICE_PATH"
  fi
fi

for d in /opt/moss/staging/template/dsh-home /srv/moss/staging/instances \
         /srv/moss/staging/services /etc/moss/staging/previews \
         /etc/moss/staging/services /etc/moss/tls \
         /etc/nginx/conf.d/moss-previews /etc/nginx/conf.d/moss-services; do
  if [ -d "$d" ]; then ok "dir $d"; else bad "dir $d is missing (run bootstrap.sh)"; fi
done

for f in /usr/local/sbin/moss-staging-services.sh \
         /usr/local/sbin/moss-staging-project-agent-start \
         /etc/systemd/system/moss-staging-agent-network.service \
         /etc/systemd/system/moss-staging-project-agent.service; do
  if [ -f "$f" ]; then ok "file $f"; else bad "file $f is missing (run bootstrap.sh)"; fi
done

# The root-ownership boundary is what keeps a moss process from turning a
# deploy-time root write into a symlink attack; a stale bootstrap must fail here.
for p in /srv/moss/staging /srv/moss/staging/instances /srv/moss/staging/services; do
  if [ -L "$p" ]; then
    bad "$p is a symlink"
  elif [ "$(stat -c '%U:%G %a' "$p" 2>/dev/null)" = "root:root 755" ]; then
    ok "$p is root:root 0755"
  else
    bad "$p must be root:root 0755 (re-run bootstrap.sh)"
  fi
done

for d in /srv/moss/staging/instances/*; do
  [ -e "$d" ] || [ -L "$d" ] || continue
  if [ -L "$d" ]; then
    bad "instance dir $d is a symlink"
  elif [ ! -d "$d" ]; then
    bad "unexpected entry $d is not a directory"
  elif [ "$(stat -c '%U:%G %a' "$d" 2>/dev/null)" = "root:root 755" ]; then
    ok "instance dir $(basename "$d") is root:root 0755"
  else
    bad "instance dir $d must be root:root 0755 (re-run bootstrap.sh)"
  fi
done

if [ -f /etc/nginx/conf.d/moss-previews.conf ]; then
  ok "nginx include /etc/nginx/conf.d/moss-previews.conf"
  if grep -q 'moss-services/\*.conf' /etc/nginx/conf.d/moss-previews.conf; then
    ok "nginx includes moss-services/*.conf"
  else
    bad "nginx include file does not include moss-services/*.conf (run bootstrap.sh)"
  fi
else
  bad "nginx include /etc/nginx/conf.d/moss-previews.conf is missing (run bootstrap.sh)"
fi

for profile in "$PROFILE" "$PROJECT_PROFILE"; do
  [ -n "$profile" ] || continue
  if [ -f "/opt/moss/staging/template/dsh-home/profiles/$profile/node_modules" ] \
      || [ -d "/opt/moss/staging/template/dsh-home/profiles/$profile/node_modules" ]; then
    ok "DSH template profile $profile"
  else
    bad "DSH template profile $profile is not installed (see README.md §模板 dsh-home)"
  fi
done

if [ -r "$CERT" ] && [ -r "$KEY" ]; then
  ok "TLS certificate $CERT"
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

if command -v node >/dev/null 2>&1; then ok "node $(node -v)"; fi
if command -v dsh >/dev/null 2>&1; then ok "dsh present"; fi

if systemctl is-active --quiet nginx; then ok "nginx is running"; else bad "nginx is not running"; fi
if nginx -t >/dev/null 2>&1; then ok "nginx configuration"; else bad "nginx -t failed"; fi

if [ "$missing" -ne 0 ]; then
  echo "$missing required item(s) missing" >&2
  exit 1
fi
echo "host check passed"
