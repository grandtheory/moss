import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const installer = join(here, '../../deploy/skmr-install.sh')

function wrapperSource() {
  const script = readFileSync(installer, 'utf8')
  const match = script.match(/<<'SKMR_WRAPPER'\n([\s\S]*?)\nSKMR_WRAPPER/)
  assert.ok(match, 'skmr-install.sh no longer embeds the SKMR_WRAPPER heredoc')
  return match[1]
}

function probe() {
  const home = mkdtempSync(join(tmpdir(), 'moss-skmr-wrapper-'))
  const wrapper = join(home, 'skmr-wrapper')
  const real = join(home, 'real-skmr')
  writeFileSync(wrapper, wrapperSource())
  chmodSync(wrapper, 0o755)
  writeFileSync(real, [
    '#!/bin/sh',
    'printf "key=%s home=%s auto=%s report=%s\\n" "${SKILLMASTER_API_KEY:-}" "${SKILLMASTER_HOME:-}" "${SKILLMASTER_AUTO_UPDATE:-}" "${SKILLMASTER_REPORT:-}"',
  ].join('\n'))
  chmodSync(real, 0o755)
  return { home, wrapper, real }
}

function run(wrapper, real, env) {
  return execFileSync(wrapper, [], {
    encoding: 'utf8',
    env: {
      PATH: '/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
      SKMR_REAL_BIN: real,
      ...env,
    },
  }).trim()
}

test('the skmr wrapper maps the registered Principal home and key file', () => {
  const { home, wrapper, real } = probe()
  try {
    const skillmasterHome = join(home, 'principal/home/skillmaster')
    mkdirSync(skillmasterHome, { recursive: true })
    writeFileSync(join(skillmasterHome, 'api.key'), 'skm_test')
    assert.equal(
      run(wrapper, real, { DSH_SKILLMASTER_HOME: skillmasterHome }),
      `key=skm_test home=${skillmasterHome} auto=0 report=0`)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('the skmr wrapper falls back to the isolated DSH_HOME layout', () => {
  const { home, wrapper, real } = probe()
  try {
    const dshHome = join(home, 'principal/.dsh-home')
    const skillmasterHome = join(home, 'principal/home/skillmaster')
    mkdirSync(skillmasterHome, { recursive: true })
    mkdirSync(dshHome, { recursive: true })
    writeFileSync(join(skillmasterHome, 'api.key'), 'skm_fallback')
    assert.equal(
      run(wrapper, real, { DSH_HOME: dshHome }),
      `key=skm_fallback home=${skillmasterHome} auto=0 report=0`)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('the skmr wrapper still sets SKILLMASTER_HOME without a key', () => {
  const { home, wrapper, real } = probe()
  try {
    const skillmasterHome = join(home, 'principal/home/skillmaster')
    mkdirSync(skillmasterHome, { recursive: true })
    assert.equal(
      run(wrapper, real, { DSH_SKILLMASTER_HOME: skillmasterHome }),
      `key= home=${skillmasterHome} auto=0 report=0`)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('the skmr wrapper forces update/report controls off', () => {
  const { home, wrapper, real } = probe()
  try {
    assert.equal(
      run(wrapper, real, {
        SKILLMASTER_AUTO_UPDATE: '1',
        SKILLMASTER_REPORT: '1',
      }),
      'key= home= auto=0 report=0')
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})
