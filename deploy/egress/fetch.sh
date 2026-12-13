#!/usr/bin/env bash
# Fetch, verify and stage the egress assets for the Online Build.
#
#   deploy/egress/fetch.sh <dir>
#
# Prints <dir> on success. The caller uploads <dir> as the egress artifact.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/egress.env"

die() { echo "egress-fetch: $*" >&2; exit 1; }

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    die "需要 sha256sum 或 shasum"
  fi
}

platform() {
  local system arch
  system="$(uname -s)"
  case "$system" in
    Linux) ;;
    *) die "只打包 linux（当前 $system）；产物只在生产主机安装" ;;
  esac
  # 目标架构显式钉住，不跟随构建机：arm64 构建机给 amd64 主机打错架构时，
  # 只会在生产 restart 时才炸。
  arch="${EGRESS_ARCH:-amd64}"
  case "$arch" in
    x86_64|amd64) arch=amd64 ;;
    arm64|aarch64) arch=arm64 ;;
    *) die "不支持的 EGRESS_ARCH：$arch" ;;
  esac
  case "$arch" in
    amd64) want="$MIHOMO_LINUX_AMD64_SHA256" ;;
    arm64) want="$MIHOMO_LINUX_ARM64_SHA256" ;;
  esac
  artifact="mihomo-linux-${arch}-${MIHOMO_VERSION}.gz"
}

fetch() {
  local dir=$1
  [ -n "$dir" ] || die "fetch 需要目标目录"
  (
    local tmp got
    platform
    mkdir -p "$dir"
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/egress-fetch.XXXXXX")"
    trap 'rm -rf -- "$tmp"' EXIT
    echo "下载 ${MIHOMO_DL_URL}/${MIHOMO_VERSION}/${artifact}" >&2
    curl -fsSL --retry 3 --retry-all-errors --retry-delay 3 \
      -o "$tmp/$artifact" "${MIHOMO_DL_URL}/${MIHOMO_VERSION}/${artifact}" \
      || die "下载 mihomo 失败"
    got="$(sha256 "$tmp/$artifact")"
    [ "$got" = "$want" ] \
      || die "mihomo 校验和不符（期望 $want，实际 $got）"
    gunzip -f "$tmp/$artifact" || die "解压 mihomo 失败"
    local bin
    bin="$(find "$tmp" -maxdepth 1 -type f -name 'mihomo*' ! -name '*.gz' | head -1)"
    [ -n "$bin" ] || die "解压后没有 mihomo 二进制"
    chmod 0755 "$bin"
    install -m 0755 "$bin" "$dir/mihomo"
    # 交叉架构产物无法在构建机上执行；那种情况只靠 SHA 校验。
    local host_arch
    host_arch="$(uname -m)"
    case "$host_arch" in
      x86_64|amd64) host_arch=amd64 ;;
      arm64|aarch64) host_arch=arm64 ;;
    esac
    if [ "$host_arch" = "$arch" ]; then
      "$dir/mihomo" -v 2>/dev/null \
        | awk -v v="$MIHOMO_VERSION" 'index($0, v) { found = 1 } END { exit found ? 0 : 1 }' \
        || die "mihomo 版本不是 $MIHOMO_VERSION"
    fi
    # 只写文件名，主机上的 `sha256sum -c` 不依赖构建机的绝对路径。
    printf '%s  mihomo\n' "$(sha256 "$dir/mihomo")" > "$dir/mihomo.sha256"

    echo "下载 ${GEOSITE_URL}" >&2
    curl -fsSL --retry 3 --retry-all-errors --retry-delay 3 \
      -o "$dir/geosite.dat" "$GEOSITE_URL" || die "下载 geosite 失败"
    got="$(sha256 "$dir/geosite.dat")"
    [ "$got" = "$GEOSITE_SHA256" ] \
      || die "geosite 校验和不符（期望 $GEOSITE_SHA256，实际 $got）"
    printf '%s  geosite.dat\n' "$(sha256 "$dir/geosite.dat")" > "$dir/geosite.sha256"
    printf 'mihomo %s\n' "$MIHOMO_VERSION" > "$dir/version"
    echo "$dir"
  )
}

fetch "$1"
