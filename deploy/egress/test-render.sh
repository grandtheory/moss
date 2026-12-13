#!/usr/bin/env bash
# Offline checks for deploy/egress/render.sh. Runs in CI; never touches a host.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d "${TMPDIR:-/tmp}/egress-render-test.XXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT

fail() { echo "test-render: $*" >&2; exit 1; }

# 1. Missing proxy fails closed.
if RESIDENTIAL_PROXY='' "$HERE/render.sh" "$tmp/missing" >/dev/null 2>&1; then
  fail "render.sh accepted an empty RESIDENTIAL_PROXY"
fi

# 2. Newline in the proxy is rejected.
if RESIDENTIAL_PROXY=$'https://u:p@127.0.0.1:12321\nINJECT=1' \
    "$HERE/render.sh" "$tmp/newline" >/dev/null 2>&1; then
  fail "render.sh accepted a newline"
fi

# 3. Plain http and unencoded delimiters are rejected.
if RESIDENTIAL_PROXY='http://user:p%40ss@127.0.0.1:12321' \
    "$HERE/render.sh" "$tmp/http" >/dev/null 2>&1; then
  fail "render.sh accepted a plain-http proxy"
fi
if RESIDENTIAL_PROXY='https://user:p#ss@127.0.0.1:12321' \
    "$HERE/render.sh" "$tmp/fragment" >/dev/null 2>&1; then
  fail "render.sh accepted an unencoded '#'"
fi

# 4. A normal proxy renders both files, 0600, with decoded credentials.
RESIDENTIAL_PROXY='https://user:p%40ss@127.0.0.1:12321' \
  "$HERE/render.sh" "$tmp/ok" >/dev/null

mode() { stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1"; }
for f in mihomo-config.yaml egress.conf mihomo.service moss-portal-egress.conf; do
  [ -f "$tmp/ok/$f" ] || fail "missing $f"
done
[ "$(mode "$tmp/ok/mihomo-config.yaml")" = "600" ] || fail "config mode"
[ "$(mode "$tmp/ok/egress.conf")" = "600" ] || fail "egress.conf mode"

grep -q 'server: "127.0.0.1"' "$tmp/ok/mihomo-config.yaml" || fail "server"
grep -q 'port: 12321' "$tmp/ok/mihomo-config.yaml" || fail "port"
grep -q 'username: "user"' "$tmp/ok/mihomo-config.yaml" || fail "username"
grep -q 'password: "p@ss"' "$tmp/ok/mihomo-config.yaml" || fail "password decode"
grep -q 'tls: true' "$tmp/ok/mihomo-config.yaml" || fail "tls"
grep -q 'GEOSITE,cn,DIRECT' "$tmp/ok/mihomo-config.yaml" || fail "geosite rule"
grep -q 'DOMAIN-SUFFIX,cn,DIRECT' "$tmp/ok/mihomo-config.yaml" || fail ".cn rule"
grep -q 'port: 7891' "$tmp/ok/mihomo-config.yaml" || fail "forced listener"
grep -q '^HTTPS_PROXY=http://127.0.0.1:7890$' "$tmp/ok/egress.conf" || fail "HTTPS_PROXY"
grep -q 'open.feedcoopapi.com' "$tmp/ok/egress.conf" || fail "NO_PROXY search host"

# 渲染结果的真实 mihomo 解析在 Online Build 里用刚下载的二进制跑（见
# .github/workflows/online-build.yml）；本脚本只在没有 mihomo 的环境跑。

echo "test-render: ok"
