#!/usr/bin/env bash
# Offline checks for deploy/egress/render.sh. Runs in CI; never touches a host.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d "${TMPDIR:-/tmp}/egress-render-test.XXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT

fail() { echo "test-render: $*" >&2; exit 1; }

# 1. Missing proxy list fails closed.
if EGRESS_PROXIES_JSON='' "$HERE/render.sh" "$tmp/missing" >/dev/null 2>&1; then
  fail "render.sh accepted an empty EGRESS_PROXIES_JSON"
fi

# 2. Invalid JSON and empty array are rejected.
if EGRESS_PROXIES_JSON='not-json' "$HERE/render.sh" "$tmp/badjson" >/dev/null 2>&1; then
  fail "render.sh accepted invalid JSON"
fi
if EGRESS_PROXIES_JSON='[]' "$HERE/render.sh" "$tmp/empty" >/dev/null 2>&1; then
  fail "render.sh accepted an empty array"
fi

# 3. Invalid node entries are rejected.
if EGRESS_PROXIES_JSON='[{"name":"a","type":"http","server":"h","port":1,"password":"p","sni":"s"}]' \
    "$HERE/render.sh" "$tmp/type" >/dev/null 2>&1; then
  fail "render.sh accepted a non-trojan node"
fi
if EGRESS_PROXIES_JSON='[{"name":"a","type":"trojan","server":"h","port":70000,"password":"p","sni":"s"}]' \
    "$HERE/render.sh" "$tmp/port" >/dev/null 2>&1; then
  fail "render.sh accepted an out-of-range port"
fi
if EGRESS_PROXIES_JSON='[{"name":"a","type":"trojan","server":"h","port":443,"password":"p"}]' \
    "$HERE/render.sh" "$tmp/nosni" >/dev/null 2>&1; then
  fail "render.sh accepted a node without sni"
fi
if EGRESS_PROXIES_JSON='[{"name":"a","type":"trojan","server":"h","port":443,"password":"p","sni":"s","injected":"x"}]' \
    "$HERE/render.sh" "$tmp/extra" >/dev/null 2>&1; then
  fail "render.sh accepted an unsupported field"
fi
if EGRESS_PROXIES_JSON='[{"name":"a","type":"trojan","server":"h","port":443,"password":"p","sni":"s"},{"name":"a","type":"trojan","server":"h2","port":443,"password":"p2","sni":"s2"}]' \
    "$HERE/render.sh" "$tmp/dup" >/dev/null 2>&1; then
  fail "render.sh accepted duplicate node names"
fi

# 4. A normal node list renders both files, 0600, with all nodes and groups.
EGRESS_PROXIES_JSON='[
  {"name":"HK-01","type":"trojan","server":"hk.example","port":443,"password":"p@ss","udp":true,"sni":"hk.sni"},
  {"name":"JP-01","type":"trojan","server":"jp.example","port":8443,"password":"secret2","udp":false,"sni":"jp.sni"}
]' "$HERE/render.sh" "$tmp/ok" >/dev/null

mode() { stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1"; }
for f in mihomo-config.yaml egress.conf mihomo.service moss-portal-egress.conf; do
  [ -f "$tmp/ok/$f" ] || fail "missing $f"
done
[ "$(mode "$tmp/ok/mihomo-config.yaml")" = "600" ] || fail "config mode"
[ "$(mode "$tmp/ok/egress.conf")" = "600" ] || fail "egress.conf mode"

grep -q 'name: "HK-01"' "$tmp/ok/mihomo-config.yaml" || fail "node name"
grep -q 'name: "JP-01"' "$tmp/ok/mihomo-config.yaml" || fail "second node name"
grep -q 'server: "hk.example"' "$tmp/ok/mihomo-config.yaml" || fail "server"
grep -q 'port: 8443' "$tmp/ok/mihomo-config.yaml" || fail "port"
grep -q 'password: "p@ss"' "$tmp/ok/mihomo-config.yaml" || fail "password"
grep -q 'udp: true' "$tmp/ok/mihomo-config.yaml" || fail "udp"
grep -q 'sni: "jp.sni"' "$tmp/ok/mihomo-config.yaml" || fail "sni"
grep -q 'name: airport' "$tmp/ok/mihomo-config.yaml" || fail "airport group"
grep -q 'MATCH,egress' "$tmp/ok/mihomo-config.yaml" || fail "match rule"
grep -q 'GEOSITE,cn,DIRECT' "$tmp/ok/mihomo-config.yaml" || fail "geosite rule"
grep -q 'DOMAIN-SUFFIX,cn,DIRECT' "$tmp/ok/mihomo-config.yaml" || fail ".cn rule"
grep -q 'port: 7891' "$tmp/ok/mihomo-config.yaml" || fail "forced listener"
grep -q '^HTTPS_PROXY=http://127.0.0.1:7890$' "$tmp/ok/egress.conf" || fail "HTTPS_PROXY"
grep -q 'open.feedcoopapi.com' "$tmp/ok/egress.conf" || fail "NO_PROXY search host"
grep -q 'DOMAIN-SUFFIX,deepseek.com,DIRECT' "$tmp/ok/mihomo-config.yaml" || fail "deepseek direct rule"
grep -q 'api.deepseek.com' "$tmp/ok/egress.conf" || fail "NO_PROXY deepseek host"

# 5. HK/TW nodes are preferred via a fallback group; the rest are the backup pool.
EGRESS_PROXIES_JSON='[
  {"name":"香港-BGP-01","type":"trojan","server":"hk.example","port":443,"password":"p","sni":"s"},
  {"name":"日本-01","type":"trojan","server":"jp.example","port":443,"password":"p","sni":"s"}
]' "$HERE/render.sh" "$tmp/preferred" >/dev/null
grep -q 'name: airport-hk-tw' "$tmp/preferred/mihomo-config.yaml" || fail "preferred group"
grep -q 'name: airport-others' "$tmp/preferred/mihomo-config.yaml" || fail "others group"
grep -q 'type: fallback' "$tmp/preferred/mihomo-config.yaml" || fail "fallback group"
grep -q 'name: "香港-BGP-01"' "$tmp/preferred/mihomo-config.yaml" || fail "preferred node"

# 渲染结果的真实 mihomo 解析在 Online Build 里用刚下载的二进制跑（见
# .github/workflows/online-build.yml）；本脚本只在没有 mihomo 的环境跑。

echo "test-render: ok"
