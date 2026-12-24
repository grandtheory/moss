#!/usr/bin/env bash
# Render the egress configuration for one release.
#
#   EGRESS_PROXIES_JSON='[{"name":"…","type":"trojan",…}]' deploy/egress/render.sh <out-dir>
#
# The JSON array holds the airport nodes (trojan): each entry needs name, type,
# server, port, password and sni; udp is optional. The array is passed through
# a protected environment variable / secret and never committed.
#
# Writes mihomo-config.yaml (0600), egress.conf (0600), and copies the static
# systemd files into <out-dir>. The output is uploaded into incoming/<sha>/ and
# installed by deploy/online/deploy.sh; nothing here is committed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT=${1:-}
[ -n "$OUT" ] || { echo "egress-render: usage: render.sh <out-dir>" >&2; exit 1; }
: "${EGRESS_PROXIES_JSON:?EGRESS_PROXIES_JSON is required}"
mkdir -p "$OUT"
umask 077

EGRESS_PROXIES_JSON="$EGRESS_PROXIES_JSON" OUT="$OUT" python3 - <<'PY'
import json
import os

out = os.environ['OUT']
raw = os.environ['EGRESS_PROXIES_JSON'].strip()
try:
    nodes = json.loads(raw)
except json.JSONDecodeError as exc:
    raise SystemExit(f'EGRESS_PROXIES_JSON is not valid JSON: {exc}')
if not isinstance(nodes, list) or not nodes:
    raise SystemExit('EGRESS_PROXIES_JSON must be a non-empty JSON array')

allowed = {'name', 'type', 'server', 'port', 'password', 'udp', 'sni'}
groups_reserved = {'egress', 'airport', 'airport-hk-tw', 'airport-others', 'DIRECT'}
seen = set()
for i, node in enumerate(nodes):
    if not isinstance(node, dict):
        raise SystemExit(f'node #{i} must be an object')
    extra = set(node) - allowed
    if extra:
        raise SystemExit(f'node #{i} has unsupported fields: {sorted(extra)}')
    if node.get('type') != 'trojan':
        raise SystemExit(f'node #{i} must be type trojan')
    for key in ('name', 'server', 'password', 'sni'):
        value = node.get(key)
        if not isinstance(value, str) or not value:
            raise SystemExit(f'node #{i} needs a non-empty string {key}')
        if '\n' in value or '\r' in value:
            raise SystemExit(f'node #{i} {key} must not contain newlines')
    name = node['name']
    if name in groups_reserved:
        raise SystemExit(f'node #{i} uses a reserved name: {name}')
    if name in seen:
        raise SystemExit(f'duplicate node name: {name}')
    seen.add(name)
    port = node.get('port')
    if isinstance(port, bool) or not isinstance(port, int) or not 1 <= port <= 65535:
        raise SystemExit(f'node #{i} port must be 1..65535')
    if 'udp' in node and not isinstance(node['udp'], bool):
        raise SystemExit(f'node #{i} udp must be a boolean')

def q(value):
    return json.dumps(value, ensure_ascii=False)

proxy_lines = []
for node in nodes:
    proxy_lines.append(f'  - name: {q(node["name"])}')
    proxy_lines.append('    type: trojan')
    proxy_lines.append(f'    server: {q(node["server"])}')
    proxy_lines.append(f'    port: {node["port"]}')
    proxy_lines.append(f'    password: {q(node["password"])}')
    proxy_lines.append(f'    udp: {"true" if node.get("udp", False) else "false"}')
    proxy_lines.append(f'    sni: {q(node["sni"])}')

names = [node['name'] for node in nodes]
preferred = [n for n in names if '香港' in n or '台湾' in n]
others = [n for n in names if n not in preferred]
probe = 'https://www.google.com/generate_204'

group_lines = [
    '  - name: egress',
    '    type: select',
    '    proxies:',
    '      - airport',
    '      - DIRECT',
]
if preferred and others:
    group_lines += [
        '  - name: airport',
        '    type: fallback',
        '    proxies:',
        '      - airport-hk-tw',
        '      - airport-others',
        f'    url: {probe}',
        '    interval: 180',
        '  - name: airport-hk-tw',
        '    type: url-test',
        '    proxies:',
        *[f'      - {q(n)}' for n in preferred],
        f'    url: {probe}',
        '    interval: 180',
        '    tolerance: 50',
        '  - name: airport-others',
        '    type: url-test',
        '    proxies:',
        *[f'      - {q(n)}' for n in others],
        f'    url: {probe}',
        '    interval: 180',
        '    tolerance: 50',
    ]
else:
    group_lines += [
        '  - name: airport',
        '    type: url-test',
        '    proxies:',
        *[f'      - {q(n)}' for n in names],
        f'    url: {probe}',
        '    interval: 180',
        '    tolerance: 50',
    ]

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
{chr(10).join(proxy_lines)}
proxy-groups:
{chr(10).join(group_lines)}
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
  - DOMAIN-SUFFIX,deepseek.com,DIRECT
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
NO_PROXY=localhost,127.0.0.1,::1,api.xiaomimimo.com,api.deepseek.com,skillmasterai.com,aliyuncs.com,grandtheory.cn,open.feedcoopapi.com
"""
with open(os.path.join(out, 'egress.conf'), 'w') as fh:
    fh.write(egress)
os.chmod(os.path.join(out, 'egress.conf'), 0o600)
PY

install -m 0644 "$HERE/mihomo.service" "$OUT/mihomo.service"
install -m 0644 "$HERE/moss-portal-egress.conf" "$OUT/moss-portal-egress.conf"
