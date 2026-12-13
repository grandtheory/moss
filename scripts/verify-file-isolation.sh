#!/usr/bin/env bash
# Linux root 下的 v4 隔离验收；macOS/非 root 返回 77（未执行，不算通过）。
set -euo pipefail

if [[ "$(uname -s)" != "Linux" ]]; then
  echo "SKIP: 需要 Linux（当前 $(uname -s)）"
  exit 77
fi
if [[ "${EUID}" -ne 0 ]]; then
  echo "SKIP: 需要 root 运行" >&2
  exit 77
fi

ROOT="$(mktemp -d /tmp/moss-isolation.XXXXXX)"
# 711 仅用于这个隔离探针的可替换祖先；生产 storage/ 与 principals/ 是
# 0755（DSH 附件库需要对 Principal home 的祖先做 open+fsync）。
chmod 711 "${ROOT}"
trap 'rm -rf "${ROOT}"' EXIT

LIB_DIR="core/harness/target/probe-libs"
if [[ ! -d "${LIB_DIR}" || -z "$(ls -A "${LIB_DIR}")" ]]; then
  echo "缺少 ${LIB_DIR}（Harness 依赖 slf4j/Jackson）。先以普通用户运行：" >&2
  echo "  mvn -B -q -f core/pom.xml -pl harness -am package dependency:copy-dependencies -DoutputDirectory=target/probe-libs -DskipTests" >&2
  exit 1
fi

CP="core/harness/target/test-classes:core/harness/target/classes"
CP="${CP}:core/domain/target/classes:core/application/target/classes"
CP="${CP}:core/adapters/filesystem/target/classes:core/adapters/dsh/target/classes"
CP="${CP}:${LIB_DIR}/*"
JAVA="$(command -v java)"

# 两次独立 JVM、同一 storage：验证 owner/mode 跨进程稳定。
"${JAVA}" -cp "${CP}" io.github.grandtheory.moss.harness.IsolationProbe \
  "${ROOT}/storage" "${ROOT}/dsh-home"
"${JAVA}" -cp "${CP}" io.github.grandtheory.moss.harness.IsolationProbe \
  "${ROOT}/storage" "${ROOT}/dsh-home"

# 负例：chown 不可用时必须 fail-closed。
FAIL_LOG="${ROOT}/fail-closed.log"
if env PATH=/nonexistent "${JAVA}" -cp "${CP}" \
    io.github.grandtheory.moss.harness.IsolationProbe \
    fail-closed "${ROOT}/fail-storage" "${ROOT}/fail-dsh" >"${FAIL_LOG}" 2>&1; then
  echo "FAIL: chown 不可用时 provision 仍然成功" >&2
  exit 1
fi
grep -q '无法建立文件隔离' "${FAIL_LOG}" || {
  echo "FAIL: chown 失败没有给出隔离错误" >&2
  cat "${FAIL_LOG}" >&2
  exit 1
}
echo "OK: fail-closed"

# 负例：chown 可用但 setpriv 缺失，必须止于启动阶段而不是静默同 UID 启动。
CHOWN="$(command -v chown)"
mkdir -p "${ROOT}/bin-chown-only"
ln -sf "${CHOWN}" "${ROOT}/bin-chown-only/chown"
SETPRIV_LOG="${ROOT}/setpriv-missing.log"
if env PATH="${ROOT}/bin-chown-only" "${JAVA}" -cp "${CP}" \
    io.github.grandtheory.moss.harness.IsolationProbe \
    fail-closed "${ROOT}/setpriv-storage" "${ROOT}/setpriv-dsh" \
    >"${SETPRIV_LOG}" 2>&1; then
  echo "FAIL: setpriv 缺失时启动仍然成功" >&2
  exit 1
fi
grep -q 'setpriv 启动失败' "${SETPRIV_LOG}" || {
  echo "FAIL: setpriv 缺失没有给出隔离错误" >&2
  cat "${SETPRIV_LOG}" >&2
  exit 1
}
echo "OK: setpriv-missing"
