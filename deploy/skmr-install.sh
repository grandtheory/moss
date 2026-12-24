#!/usr/bin/env bash
# Fetch, verify and install the pinned SkillMaster CLI (`skmr`).
#
#   deploy/skmr-install.sh fetch <dir>    # download + verify; prints <dir>/skmr
#   deploy/skmr-install.sh bootstrap      # fetch to a temp dir, install, clean up
#   deploy/skmr-install.sh install <bin>  # root: atomically install <bin> to /usr/local/bin
#   deploy/skmr-install.sh version        # print the pinned version
#
# The version and the tarball checksums live in ./skmr.env. The binary is never
# committed; CI and hosts fetch it from the pinned URL and verify SHA-256.
# The Host process sets SKILLMASTER_AUTO_UPDATE=0, so an installed CLI does
# not upgrade itself behind a release.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/skmr.env"

die() { echo "skmr-install: $*" >&2; exit 1; }

CLEANUP_DIRS=()
cleanup() {
  local dir
  for dir in "${CLEANUP_DIRS[@]:-}"; do
    [ -n "$dir" ] && rm -rf -- "$dir"
  done
  # 没有待清理目录时，循环最后一条命令返回 1；EXIT trap 会把它带成脚本的
  # 退出码，让成功的 fetch/version 也被判失败。空数组时显式返回成功；
  # 有目录且 rm 失败时仍会按 set -e 退出非 0。
  return 0
}
trap cleanup EXIT

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    die "需要 sha256sum 或 shasum 来核对校验和"
  fi
}

platform() {
  local system arch
  system="$(uname -s)"
  arch="$(uname -m)"
  case "$system" in
    Linux) os=linux ;;
    Darwin) os=darwin ;;
    *) die "不支持的平台：${system}（只打包 linux / darwin）" ;;
  esac
  case "$arch" in
    x86_64|amd64) arch=amd64 ;;
    arm64|aarch64) arch=arm64 ;;
    *) die "不支持的架构：$arch" ;;
  esac
  case "$os-$arch" in
    linux-amd64) want="$SKMR_LINUX_AMD64_SHA256" ;;
    linux-arm64) want="$SKMR_LINUX_ARM64_SHA256" ;;
    darwin-amd64) want="$SKMR_DARWIN_AMD64_SHA256" ;;
    darwin-arm64) want="$SKMR_DARWIN_ARM64_SHA256" ;;
    *) die "没有为 $os-$arch 钉 checksum；用官方 install.sh 或补 deploy/skmr.env" ;;
  esac
  artifact="skillmaster_${os}_${arch}.tar.gz"
}

fetch() {
  local dir=$1
  [ -n "$dir" ] || die "fetch 需要目标目录"
  # 整体放进子 shell：`fetch` 常在命令替换里执行，父 shell 的 EXIT trap 不会跑；
  # 子 shell 自己的 trap 同时覆盖成功和失败路径，失败时也不留下载目录。
  (
    local tmp
    platform
    mkdir -p "$dir"
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/skmr-fetch.XXXXXX")"
    trap 'rm -rf -- "$tmp"' EXIT
    echo "下载 ${SKMR_DL_URL}/${artifact}（skmr ${SKMR_VERSION}）" >&2
    curl -fsSL --retry 3 --retry-delay 2 -o "$tmp/$artifact" "$SKMR_DL_URL/$artifact" \
      || die "下载失败：$SKMR_DL_URL/$artifact"
    local got
    got="$(sha256 "$tmp/$artifact")"
    [ "$got" = "$want" ] \
      || die "校验和不符：${artifact}（期望 ${want}，实际 ${got}）——已停止"
    tar -xzf "$tmp/$artifact" -C "$tmp" || die "解包失败：$artifact"
    [ -f "$tmp/skmr" ] || die "$artifact 里没有 skmr"
    install -m 0755 "$tmp/skmr" "$dir/skmr" \
      || die "写不进 $dir/skmr"
    echo "$dir/skmr"
  )
}

install_binary() {
  local binary=$1 target="${SKMR_INSTALL_DIR:-/usr/local/bin}/skmr" \
    wrapper_dir="${SKMR_WRAPPER_DIR:-/usr/local/sbin}" out
  [ "$(id -u)" = 0 ] || die "install 需要 root（目标 ${target}）"
  [ -f "$binary" ] || die "找不到 $binary"
  out="$("$binary" --version 2>/dev/null || true)"
  case "$out" in
    "skmr $SKMR_VERSION"*) ;;
    *) die "$binary 的版本不是钉住的 skmr ${SKMR_VERSION}（输出：${out:-空}）" ;;
  esac
  install -d -m 755 "$(dirname "$target")"
  install -m 0755 "$binary" "$target.new" || die "写不进 $target.new"
  mv -f "$target.new" "$target" || die "换不了 $target"
  # DSH 的 bash 工具只注入 DSH_*，Host 的 SKILLMASTER_* 不会进模型 shell。
  # 包装脚本从 Principal home 的 api.key 取凭据，再把真实二进制放在
  # /usr/local/bin/skmr 供部署 workflow 直接覆盖升级。
  [ "$wrapper_dir" != "$(dirname "$target")" ] \
    || die "SKMR_WRAPPER_DIR 不能与 SKMR_INSTALL_DIR 相同（wrapper 会覆盖真实二进制）"
  install -d -m 755 "$wrapper_dir"
  cat > "$wrapper_dir/skmr" <<'SKMR_WRAPPER'
#!/bin/sh
sm_home=""
if [ -n "${DSH_SKILLMASTER_HOME:-}" ] && [ -d "$DSH_SKILLMASTER_HOME" ]; then
  sm_home="$DSH_SKILLMASTER_HOME"
elif [ -n "${DSH_HOME:-}" ]; then
  # 隔离模式的回退：DSH_HOME=<principal>/.dsh-home；非隔离时由插件注入
  # DSH_SKILLMASTER_HOME，不会走到这里。参数展开避免依赖外部 dirname。
  case "$DSH_HOME" in
    */*) sm_home="${DSH_HOME%/*}/home/skillmaster" ;;
  esac
fi
if [ -n "$sm_home" ] && [ -d "$sm_home" ]; then
  SKILLMASTER_HOME="$sm_home"
  export SKILLMASTER_HOME
  if [ -r "$sm_home/api.key" ]; then
    SKILLMASTER_API_KEY=""
    IFS= read -r SKILLMASTER_API_KEY < "$sm_home/api.key" || true
    export SKILLMASTER_API_KEY
  fi
fi
# Host 进程设置了这两个开关，但 bash 工具只注入 DSH_*，所以模型直接跑 skmr
# 时它们不会生效；在 wrapper 里补上，避免自升级和上报绕过部署策略。
SKILLMASTER_AUTO_UPDATE=0
SKILLMASTER_REPORT=0
export SKILLMASTER_AUTO_UPDATE SKILLMASTER_REPORT
exec "${SKMR_REAL_BIN:-/usr/local/bin/skmr}" "$@"
SKMR_WRAPPER
  chmod 0755 "$wrapper_dir/skmr"
  out="$("$target" --version 2>/dev/null || true)"
  case "$out" in
    "skmr $SKMR_VERSION"*) echo "已安装 ${target}（${out}），wrapper ${wrapper_dir}/skmr" ;;
    *) die "$target 装好了但跑不起来" ;;
  esac
}

case "${1:-}" in
  fetch) [ "$#" -eq 2 ] || die "usage: skmr-install.sh fetch <dir>"; fetch "$2" ;;
  bootstrap)
    [ "$#" -eq 1 ] || die "usage: skmr-install.sh bootstrap"
    work="$(mktemp -d "${TMPDIR:-/tmp}/skmr-bootstrap.XXXXXX")"
    CLEANUP_DIRS+=("$work")
    binary="$(fetch "$work")"
    install_binary "$binary"
    ;;
  install) [ "$#" -eq 2 ] || die "usage: skmr-install.sh install <binary>"; install_binary "$2" ;;
  version) echo "$SKMR_VERSION" ;;
  *) die "usage: skmr-install.sh fetch <dir> | bootstrap | install <binary> | version" ;;
esac
