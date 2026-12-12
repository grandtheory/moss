#!/usr/bin/env bash
# Print the SHA-256 certificate fingerprint used by Digital Asset Links.
#
#   fingerprint.sh <keystore> <alias>       # from the keystore
#   fingerprint.sh --apk <app-release.apk>  # from a signed APK
#
# Password can come from MOSS_TWA_KEYSTORE_PASSWORD (storepass).
set -euo pipefail

if [[ "${1:-}" == "--apk" ]]; then
  apk="${2:?用法: fingerprint.sh --apk <apk>}"
  if ! command -v apksigner >/dev/null 2>&1; then
    echo "找不到 apksigner；把 Android SDK build-tools 加进 PATH 后重试" >&2
    exit 2
  fi
  if ! fingerprint="$(apksigner verify --print-certs "$apk" \
    | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' \
    | head -n 1 \
    | tr '[:lower:]' '[:upper:]' \
    | tr -d ':' \
    | sed 's/\(..\)/\1:/g; s/:$//')"; then
    echo "apksigner 读取失败；检查 APK 与 Android SDK build-tools" >&2
    exit 1
  fi
  if [[ ! "$fingerprint" =~ ^([0-9A-F]{2}:){31}[0-9A-F]{2}$ ]]; then
    echo "无法从 APK 读取 SHA-256 指纹" >&2
    exit 1
  fi
  printf '%s\n' "$fingerprint"
  exit 0
fi

keystore="${1:?用法: fingerprint.sh <keystore> <alias> 或 --apk <apk>}"
alias="${2:?需要 key alias}"

if ! command -v keytool >/dev/null 2>&1; then
  echo "找不到 keytool；需要 JDK 17+" >&2
  exit 2
fi

args=(-list -v -keystore "$keystore" -alias "$alias")
if [[ -n "${MOSS_TWA_KEYSTORE_PASSWORD:-}" ]]; then
  args+=(-storepass:env MOSS_TWA_KEYSTORE_PASSWORD)
fi

if ! fingerprint="$(keytool "${args[@]}" \
  | sed -n 's/^[[:space:]]*SHA256: //p' \
  | head -n 1 \
  | tr '[:lower:]' '[:upper:]')"; then
  echo "keytool 读取失败；检查 keystore 路径/别名/密码" >&2
  exit 1
fi
if [[ ! "$fingerprint" =~ ^([0-9A-F]{2}:){31}[0-9A-F]{2}$ ]]; then
  echo "无法从 keystore 读取 SHA-256 指纹（检查路径/别名/密码）" >&2
  exit 1
fi
printf '%s\n' "$fingerprint"
