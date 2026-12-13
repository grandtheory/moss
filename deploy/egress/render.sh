#!/usr/bin/env bash
# Render the egress configuration for one release.
#
#   RESIDENTIAL_PROXY='https://user:pass@host:port' deploy/egress/render.sh <out-dir>
#
# Only https:// is accepted; special characters in the credentials must be
# percent-encoded (an unencoded #/?/ is rejected rather than silently cut).
#
# Writes mihomo-config.yaml (0600), egress.conf (0600), and copies the static
# systemd files into <out-dir>. The output is uploaded into incoming/<sha>/ and
# installed by deploy/online/deploy.sh; nothing here is committed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=${1:-}
[ -n "$OUT" ] || { echo "egress-render: usage: render.sh <out-dir>" >&2; exit 1; }
: "${RESIDENTIAL_PROXY:?RESIDENTIAL_PROXY is required}"
case "$RESIDENTIAL_PROXY" in
  *$'\n'*|*$'\r'*) echo "egress-render: RESIDENTIAL_PROXY must be one line" >&2; exit 1 ;;
esac
mkdir -p "$OUT"
umask 077

RESIDENTIAL_PROXY="$RESIDENTIAL_PROXY" OUT="$OUT" python3 - <<'PY'
import json
import os
import urllib.parse

out = os.environ['OUT']
raw = os.environ['RESIDENTIAL_PROXY'].strip()
u = urllib.parse.urlsplit(raw)
# 到代理网关这一段必须 TLS（明文 CONNECT 会被 reset），所以只接受 https://。
if u.scheme != 'https':
    raise SystemExit('RESIDENTIAL_PROXY must be https://user:pass@host:port')
# 未编码的 #/?/ 会被 urlsplit 当成 fragment/query/path，凭据被静默截断。
if u.fragment or u.query or u.path not in ('', '/'):
    raise SystemExit('RESIDENTIAL_PROXY credentials must be percent-encoded')
if not u.hostname or not u.port or not u.username or not u.password:
    raise SystemExit('RESIDENTIAL_PROXY needs host, port, username and password')
user = urllib.parse.unquote(u.username)
password = urllib.parse.unquote(u.password)
for value in (user, password):
    if '\n' in value or '\r' in value:
        raise SystemExit('proxy credentials must not contain newlines')

config = f"""mixed-port: 7890
allow-lan: false
bind-address: 127.0.0.1
mode: rule
log-level: warning
geodata-mode: true
dns:
  enable: true
  listen: 127.0.0.1:1053
  ipv6: false
  nameserver:
    - 223.5.5.5
    - 119.29.29.29
proxies:
  - name: residential
    type: http
    server: {json.dumps(u.hostname)}
    port: {u.port}
    username: {json.dumps(user)}
    password: {json.dumps(password)}
    tls: true
proxy-groups:
  - name: egress
    type: select
    proxies:
      - residential
      - DIRECT
listeners:
  - name: egress-forced
    type: mixed
    port: 7891
    listen: 127.0.0.1
    proxy: egress
  - name: direct-forced
    type: mixed
    port: 7892
    listen: 127.0.0.1
    proxy: DIRECT
rules:
  - IP-CIDR,127.0.0.0/8,DIRECT,no-resolve
  - IP-CIDR,10.0.0.0/8,DIRECT,no-resolve
  - IP-CIDR,172.16.0.0/12,DIRECT,no-resolve
  - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
  - GEOSITE,cn,DIRECT
  - DOMAIN-SUFFIX,cn,DIRECT
  - DOMAIN-SUFFIX,xiaomimimo.com,DIRECT
  - DOMAIN-SUFFIX,skillmasterai.com,DIRECT
  - DOMAIN-SUFFIX,aliyuncs.com,DIRECT
  - DOMAIN-SUFFIX,feedcoopapi.com,DIRECT
  - DOMAIN-SUFFIX,grandtheory.cn,DIRECT
  - DOMAIN-SUFFIX,qq.com,DIRECT
  - MATCH,egress
"""
with open(os.path.join(out, 'mihomo-config.yaml'), 'w') as fh:
    fh.write(config)
os.chmod(os.path.join(out, 'mihomo-config.yaml'), 0o600)

egress = """HTTP_PROXY=http://127.0.0.1:7890
HTTPS_PROXY=http://127.0.0.1:7890
NO_PROXY=localhost,127.0.0.1,::1,api.xiaomimimo.com,skillmasterai.com,aliyuncs.com,grandtheory.cn,open.feedcoopapi.com
"""
with open(os.path.join(out, 'egress.conf'), 'w') as fh:
    fh.write(egress)
os.chmod(os.path.join(out, 'egress.conf'), 0o600)
PY

install -m 0644 "$HERE/mihomo.service" "$OUT/mihomo.service"
install -m 0644 "$HERE/moss-portal-egress.conf" "$OUT/moss-portal-egress.conf"
