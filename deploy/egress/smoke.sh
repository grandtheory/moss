#!/usr/bin/env bash
# Check the local egress: foreign sites through the airport upstream,
# domestic services direct. Run on the production host after a deploy.
#
#   deploy/egress/smoke.sh [proxy-url]
set -euo pipefail
PROXY=${1:-http://127.0.0.1:7890}
fail=0
check() {
  local label=$1 url=$2 want=$3 args=()
  shift 3
  if [ "$#" -gt 0 ]; then args=("$@"); fi
  local out code
  out="$(curl -s -o /dev/null --max-time 30 "${args[@]}" -w '%{http_code} %{time_total}' "$url" 2>/dev/null || true)"
  code="${out%% *}"
  printf '%-28s %s\n' "$label" "${out:-unreachable}"
  case "$want" in
    foreign) case "$code" in 2*|3*) ;; *) fail=1 ;; esac ;;
    direct) case "$code" in 2*|3*|4*) ;; *) fail=1 ;; esac ;;
  esac
}
check 'google (airport)' https://www.google.com foreign -x "$PROXY"
check 'x.com (airport)' https://x.com foreign -x "$PROXY"
check 'anthropic (airport)' https://www.anthropic.com foreign -x "$PROXY"
check 'mimo api (direct)' https://api.xiaomimimo.com direct -x "$PROXY"
check 'deepseek api (direct)' https://api.deepseek.com direct -x "$PROXY"
check 'skillmaster (direct)' https://console.skillmasterai.com direct -x "$PROXY"
if [ "$fail" -ne 0 ]; then
  echo "egress smoke: FAIL" >&2
  exit 1
fi
echo "egress smoke: ok"
