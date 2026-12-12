#!/usr/bin/env bash
# List server names in an existing nginx site that the given roles would drop.
#
#   check-nginx-domains.sh <conf> <primary> [legacy-comma-list]
#
# Prints each uncovered server_name (one per line) to stdout and exits 3 when
# any exist. Exits 0 when the file is absent or every name is covered. Pure:
# used by bootstrap.sh and by the offline tests.
set -euo pipefail

conf=$1
primary=$2
legacy=${3:-}

[ -f "$conf" ] || exit 0

covered_names=("$primary")
if [ -n "$legacy" ]; then
  IFS=',' read -r -a legacy_names <<< "$legacy"
  covered_names+=("${legacy_names[@]}")
fi

uncovered=0
while IFS= read -r name; do
  [ -n "$name" ] || continue
  covered=0
  for d in "${covered_names[@]}"; do
    [ "$name" = "$d" ] && covered=1
  done
  if [ "$covered" = 0 ]; then
    printf '%s\n' "$name"
    uncovered=1
  fi
done < <(awk '
  /^[[:space:]]*server_name[[:space:]]/ {
    n = split($0, a, " ")
    for (i = 2; i <= n; i++) { gsub(/;/, "", a[i]); if (a[i] != "") print a[i] }
  }' "$conf")

[ "$uncovered" = 0 ] || exit 3
