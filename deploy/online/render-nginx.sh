#!/usr/bin/env bash
# Render the production nginx site to stdout. Pure: reads environment variables
# and the templates next to this script, never touches /etc and never calls
# nginx. `bootstrap.sh` installs the output; tests render it directly.
#
#   MOSS_PROD_DOMAIN           primary domain (default moss.skillmasterai.com)
#   MOSS_PROD_LEGACY_DOMAINS   optional, comma separated; v21 allows at most one
#   MOSS_PROD_PORT             portal port (default 18700; leading zeros normalized)
#   MOSS_TLS_CERT / _KEY       primary certificate pair (default tls-skillmaster/)
#   MOSS_TLS_LEGACY_CERT / _KEY legacy certificate pair (required with a legacy)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"

PRIMARY="${MOSS_PROD_DOMAIN:-moss.skillmasterai.com}"
LEGACY_RAW="${MOSS_PROD_LEGACY_DOMAINS:-}"
PORT="${MOSS_PROD_PORT:-18700}"
CERT="${MOSS_TLS_CERT:-/etc/moss/tls-skillmaster/fullchain.pem}"
KEY="${MOSS_TLS_KEY:-/etc/moss/tls-skillmaster/privkey.pem}"
LEGACY_CERT="${MOSS_TLS_LEGACY_CERT:-}"
LEGACY_KEY="${MOSS_TLS_LEGACY_KEY:-}"

fail() { echo "render-nginx: $*" >&2; exit 2; }

valid_domain() {
  [[ "$1" =~ ^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$ ]]
}

valid_path() {
  [ -n "$1" ] && [[ "$1" == /* ]] && [[ ! "$1" =~ [[:space:]] ]]
}

valid_domain "$PRIMARY" || fail "MOSS_PROD_DOMAIN is not a valid domain: '$PRIMARY'"
[[ "$PORT" =~ ^[0-9]{1,5}$ ]] \
  || fail "MOSS_PROD_PORT must be 1..65535: '$PORT'"
PORT=$((10#$PORT))
[ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] \
  || fail "MOSS_PROD_PORT must be 1..65535: '$PORT'"
valid_path "$CERT" || fail "MOSS_TLS_CERT must be an absolute path without whitespace: '$CERT'"
valid_path "$KEY" || fail "MOSS_TLS_KEY must be an absolute path without whitespace: '$KEY'"

LEGACY=""
if [ -n "$LEGACY_RAW" ]; then
  case "$LEGACY_RAW" in
    *$'\n'*) fail "MOSS_PROD_LEGACY_DOMAINS must be a single line" ;;
  esac
  IFS=',' read -r -a legacy_domains <<< "$LEGACY_RAW"
  count=0
  for candidate in "${legacy_domains[@]}"; do
    candidate="${candidate//[[:space:]]/}"
    [ -n "$candidate" ] || fail "MOSS_PROD_LEGACY_DOMAINS has an empty entry"
    valid_domain "$candidate" \
      || fail "MOSS_PROD_LEGACY_DOMAINS has an invalid domain: '$candidate'"
    [ "$candidate" != "$PRIMARY" ] \
      || fail "MOSS_PROD_LEGACY_DOMAINS equals the primary domain: '$candidate'"
    LEGACY="$candidate"
    count=$((count + 1))
  done
  [ "$count" -le 1 ] \
    || fail "v21 supports at most one legacy domain in MOSS_PROD_LEGACY_DOMAINS, got $count"
  [ -n "$LEGACY_CERT" ] && [ -n "$LEGACY_KEY" ] \
    || fail "MOSS_TLS_LEGACY_CERT and MOSS_TLS_LEGACY_KEY are required with a legacy domain"
  valid_path "$LEGACY_CERT" \
    || fail "MOSS_TLS_LEGACY_CERT must be an absolute path without whitespace: '$LEGACY_CERT'"
  valid_path "$LEGACY_KEY" \
    || fail "MOSS_TLS_LEGACY_KEY must be an absolute path without whitespace: '$LEGACY_KEY'"
fi

escape() { printf '%s' "$1" | sed -e 's/[\\&|]/\\&/g'; }

primary_esc=$(escape "$PRIMARY")
port_esc=$(escape "$PORT")
cert_esc=$(escape "$CERT")
key_esc=$(escape "$KEY")

sed -e "s|@DOMAIN@|$primary_esc|g" \
    -e "s|@PORT@|$port_esc|g" \
    -e "s|@CERT@|$cert_esc|g" \
    -e "s|@KEY@|$key_esc|g" \
    "$HERE/nginx.conf.in"

if [ -n "$LEGACY" ]; then
  legacy_esc=$(escape "$LEGACY")
  legacy_cert_esc=$(escape "$LEGACY_CERT")
  legacy_key_esc=$(escape "$LEGACY_KEY")
  sed -e "s|@LEGACY_DOMAIN@|$legacy_esc|g" \
      -e "s|@PRIMARY_DOMAIN@|$primary_esc|g" \
      -e "s|@LEGACY_CERT@|$legacy_cert_esc|g" \
      -e "s|@LEGACY_KEY@|$legacy_key_esc|g" \
      "$HERE/nginx.legacy.conf.in"
fi
