#!/usr/bin/env bash
# First-run layout for the shared pre-release host. Creates only the user,
# directories, shared-service units and nginx include the deploy expects; it
# does not render secrets, install packages or start services.
#
# Run as root after Java 25, Node, dsh, nginx, rsync and the TLS certificate
# are in place (see README.md).
#
#   sudo deploy/staging/bootstrap.sh
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }

if ! id moss >/dev/null 2>&1; then
  useradd --system --user-group --create-home --shell /usr/sbin/nologin moss
fi

install -d -o moss -g moss -m 750 /opt/moss/staging/template
# The instance parent is root-owned so a moss process cannot rename an
# instance directory or replace it with a symlink that root would follow.
for p in /srv/moss/staging /srv/moss/staging/instances; do
  if [ -L "$p" ]; then
    echo "bootstrap: refusing symlink $p" >&2
    exit 1
  fi
done
install -d -o root -g root -m 755 /srv/moss/staging /srv/moss/staging/instances
# Normalize instance directories created by older layouts. Non-recursive: the
# moss-owned dsh-home/storage/work below them keep their owner.
for d in /srv/moss/staging/instances/*; do
  [ -e "$d" ] || [ -L "$d" ] || continue
  if [ -L "$d" ]; then
    echo "bootstrap: refusing symlink instance directory $d" >&2
    exit 1
  fi
  if [ ! -d "$d" ]; then
    echo "bootstrap: refusing non-directory instance entry $d" >&2
    exit 1
  fi
  chown root:root "$d"
  chmod 755 "$d"
done
for p in /srv/moss/staging/services /etc/moss/staging/services /etc/moss/staging/previews; do
  if [ -L "$p" ]; then
    echo "bootstrap: refusing symlink $p" >&2
    exit 1
  fi
done
install -d -o root -g root -m 755 /srv/moss/staging/services
install -d -o root -g root -m 755 /etc/moss/staging
install -d -o root -g moss -m 710 /etc/moss/staging/services
install -d -m 700 /etc/moss/staging/previews /etc/moss/tls
install -d -m 755 /etc/nginx/conf.d/moss-previews /etc/nginx/conf.d/moss-services

install -m 755 "$(dirname "$0")/preview.sh" /usr/local/sbin/moss-preview.sh
install -m 755 "$(dirname "$0")/host-check.sh" /usr/local/sbin/moss-host-check.sh
install -m 755 "$(dirname "$0")/services.sh" /usr/local/sbin/moss-staging-services.sh
install -m 755 "$(dirname "$0")/project-agent-start.sh" /usr/local/sbin/moss-staging-project-agent-start
install -m 644 "$(dirname "$0")/systemd/moss-staging-agent-network.service" \
  /etc/systemd/system/moss-staging-agent-network.service
install -m 644 "$(dirname "$0")/systemd/moss-staging-project-agent.service" \
  /etc/systemd/system/moss-staging-project-agent.service
systemctl daemon-reload

# SkillMaster CLI：与生产同一个钉住版本；多个实例共用 /usr/local/bin/skmr。
install -m 755 "$(dirname "$0")/../skmr-install.sh" /usr/local/sbin/moss-skmr-install.sh
install -m 644 "$(dirname "$0")/../skmr.env" /usr/local/sbin/skmr.env
/usr/local/sbin/moss-skmr-install.sh bootstrap || {
  echo "bootstrap: SkillMaster CLI install failed (see deploy/skmr.env)" >&2
  exit 1
}

# One file in the top-level conf.d directory pulls in every instance include
# and defines the WebSocket upgrade map. nginx includes conf.d/*.conf, not
# subdirectories, so this is the single entry point.
cat > /etc/nginx/conf.d/moss-previews.conf <<'EOF'
map $http_upgrade $moss_connection_upgrade {
    default upgrade;
    ''      close;
}

include /etc/nginx/conf.d/moss-previews/*.conf;
include /etc/nginx/conf.d/moss-services/*.conf;
EOF
chmod 644 /etc/nginx/conf.d/moss-previews.conf

nginx -t
echo "staging host layout ready; run moss-host-check.sh next."
