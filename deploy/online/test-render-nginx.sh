#!/usr/bin/env bash
# Offline tests for render-nginx.sh and check-nginx-domains.sh: no root, no
# nginx, no real certificates.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
RENDER="$HERE/render-nginx.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

render() { # render <out> [env assignments...]
  local out="$1"; shift
  env -i PATH="$PATH" "$@" bash "$RENDER" > "$out"
}

expect_exit_2() { # expect_exit_2 <name> [env assignments...]
  local name="$1"; shift
  set +e
  env -i PATH="$PATH" "$@" bash "$RENDER" > "$tmp/$name.out" 2> "$tmp/$name.err"
  local status=$?
  set -e
  [ "$status" -eq 2 ] || fail "$name: expected exit 2, got $status"
  [ -s "$tmp/$name.err" ] || fail "$name: expected an error on stderr"
  [ ! -s "$tmp/$name.out" ] || fail "$name: wrote configuration to stdout despite failing"
}

# T1: primary + legacy
render "$tmp/main.conf" \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=old.example.com \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem

grep -q 'server_name moss.example.com;' "$tmp/main.conf" || fail "T1: primary server_name missing"
grep -q 'proxy_pass http://127.0.0.1:18700;' "$tmp/main.conf" || fail "T1: proxy_pass missing"
grep -q 'ssl_certificate     /tmp/cert.pem;' "$tmp/main.conf" || fail "T1: primary certificate missing"
grep -q 'server_name old.example.com;' "$tmp/main.conf" || fail "T1: legacy server_name missing"
grep -q 'ssl_certificate     /tmp/legacy-cert.pem;' "$tmp/main.conf" || fail "T1: legacy certificate missing"
[ "$(grep -c 'location /.well-known/acme-challenge/' "$tmp/main.conf")" -ge 2 ] \
  || fail "T1: ACME location missing (primary and legacy port 80)"
[ "$(grep -c 'return 301 https://moss.example.com\$request_uri;' "$tmp/main.conf")" -eq 2 ] \
  || fail "T1: expected two legacy 301 blocks"
[ "$(grep -c 'map \$http_upgrade \$moss_prod_connection_upgrade' "$tmp/main.conf")" -eq 1 ] \
  || fail "T1: map must appear exactly once"

# The legacy 443 block must not proxy.
awk '/server_name old.example.com;/{in_legacy=1} in_legacy && /proxy_pass/{bad=1} /^}/{if(in_legacy){in_legacy=0}} END{exit bad?0:1}' \
  "$tmp/main.conf" && fail "T1: legacy block proxies"

# T2: idempotent
render "$tmp/a.conf" \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=old.example.com \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem
render "$tmp/b.conf" \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=old.example.com \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem
cmp "$tmp/a.conf" "$tmp/b.conf" || fail "T2: rendering is not byte-for-byte stable"

# T3: reversed roles
render "$tmp/reversed.conf" \
  MOSS_PROD_DOMAIN=old.example.com \
  MOSS_PROD_LEGACY_DOMAINS=moss.example.com \
  MOSS_TLS_CERT=/tmp/legacy-cert.pem MOSS_TLS_KEY=/tmp/legacy-key.pem \
  MOSS_TLS_LEGACY_CERT=/tmp/cert.pem MOSS_TLS_LEGACY_KEY=/tmp/key.pem
grep -q 'return 301 https://old.example.com\$request_uri;' "$tmp/reversed.conf" \
  || fail "T3: reversed 301 target missing"
grep -q 'proxy_pass http://127.0.0.1:18700;' "$tmp/reversed.conf" \
  || fail "T3: reversed primary proxy missing"

# Defaults stay a working pair: the default primary domain and its default
# certificate live in the same directory.
render "$tmp/defaults.conf"
grep -q 'server_name moss.skillmasterai.com;' "$tmp/defaults.conf" || fail "defaults: primary server_name missing"
grep -q 'ssl_certificate     /etc/moss/tls-skillmaster/fullchain.pem;' "$tmp/defaults.conf" \
  || fail "defaults: primary certificate does not match the default domain"
grep -q 'proxy_pass http://127.0.0.1:18700;' "$tmp/defaults.conf" || fail "defaults: proxy_pass missing"

# Ports are normalized like the deploy workflow normalizes PROD_PORT:
# `$((10#$PORT))`, so 01870 becomes 1870 in both places.
render "$tmp/port.conf" \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_PORT=01870 \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem
grep -q 'proxy_pass http://127.0.0.1:1870;' "$tmp/port.conf" || fail "port: leading zeros were not normalized"

# T4: invalid inputs (exit 2, message on stderr, no configuration on stdout)
expect_exit_2 bad-domain MOSS_PROD_DOMAIN=Bad_Domain
expect_exit_2 too-many-legacy \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=a.example.com,b.example.com \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem
expect_exit_2 legacy-without-cert \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=old.example.com
expect_exit_2 legacy-multiline \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=$'a.example.com\nb.example.com' \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem
expect_exit_2 cert-with-space \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_TLS_CERT='/tmp/bad path.pem'
expect_exit_2 port-out-of-range \
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_PORT=70000 \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem

# Role guard: every existing server_name must be covered by the new roles.
printf 'server {\n    server_name a.example.com b.example.com;\n}\n' > "$tmp/site.conf"
if bash "$HERE/check-nginx-domains.sh" "$tmp/site.conf" a.example.com "" > "$tmp/guard.out" 2>&1; then
  fail "guard: an uncovered server_name was not reported"
fi
grep -qx 'b.example.com' "$tmp/guard.out" || fail "guard: uncovered name missing from output"
bash "$HERE/check-nginx-domains.sh" "$tmp/site.conf" a.example.com "b.example.com" >/dev/null \
  || fail "guard: covered names were reported as dropped"
bash "$HERE/check-nginx-domains.sh" "$tmp/absent.conf" a.example.com >/dev/null \
  || fail "guard: a missing config must not fail"

echo "render-nginx tests passed"
