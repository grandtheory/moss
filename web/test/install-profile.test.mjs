import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = join(here, '../src')

test('the Moss profile defaults Work details to compact so reasoning previews stay hidden', () => {
  const patch = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
  assert.match(patch, /- id: ui-chat\n\s+config:\n\s+transcriptView: compact/m)
})

test('the Moss profile declares that MiMo accepts unsigned thinking', () => {
  const patch = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
  const xiaomi = patch.slice(patch.indexOf('xiaomi:'), patch.indexOf('models:', patch.indexOf('xiaomi:')))
  assert.match(xiaomi, /compat:\n\s+allowEmptySignature: true/)
})

test('install-profile copies the vendored mobile UI and its patch row', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-mobile-profile-'))
  try {
    execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
    ], { stdio: 'pipe' })

    const profile = join(home, 'profiles/moss-web')
    const plugin = join(profile, 'plugins/moss-mobile-ui')
    assert.ok(existsSync(join(plugin, 'index.mjs')), 'profile entry is missing')
    assert.ok(existsSync(join(plugin, 'package.json')), 'package metadata is missing')
    assert.ok(existsSync(join(plugin, 'lib/client.js')), 'client bundle is missing')
    assert.ok(existsSync(join(plugin, 'LICENSE')), 'upstream license is missing')
    assert.ok(existsSync(join(plugin, 'NOTICE')), 'attribution notice is missing')
    assert.ok(existsSync(join(plugin, 'FORK.md')), 'fork notes are missing')

    const sessionTools = join(profile, 'plugins/moss-session-tools')
    assert.ok(existsSync(join(sessionTools, 'index.mjs')), 'session tools are missing')

    const patch = readFileSync(join(profile, 'cordis.patch.yml'), 'utf8')
    assert.match(patch, /id: dsh-web-mobile/)
    assert.match(patch, /plugins\/moss-mobile-ui\/index\.mjs/)
    assert.match(patch, /id: moss-session-tools/)
    assert.match(patch, /plugins\/moss-session-tools\/index\.mjs/)
    // 上游包里没有宿主半部入口；Moss 的 index.mjs 必须导出 lib/index.js。
    assert.match(
      readFileSync(join(plugin, 'index.mjs'), 'utf8'),
      /export \* from '\.\/lib\/index\.js'/)
    // 移动 UI 依赖 workbench client 的 slot 注入，排在它后面。
    assert.ok(patch.indexOf('id: dsh-web-mobile') > patch.indexOf('id: moss-workbench-client'))
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('the Moss profile installs the inline visualizer', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-visualizer-profile-'))
  try {
    execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
    ], { stdio: 'pipe' })

    const profile = join(home, 'profiles/moss-web')
    const pkg = JSON.parse(readFileSync(join(profile, 'package.json'), 'utf8'))
    assert.equal(pkg.dependencies['@nagi-ovo/dsh-visualize'], '0.1.11')

    const patch = readFileSync(join(profile, 'cordis.patch.yml'), 'utf8')
    assert.match(patch, /- id: dsh-visualize\n\s+name: '@nagi-ovo\/dsh-visualize'/)
    assert.match(
      patch,
      /- id: moss-visualize-guidance\n\s+name: \.\/plugins\/moss-visualize-guidance\/index\.mjs/)
    assert.ok(existsSync(join(profile, 'plugins/moss-visualize-guidance/index.mjs')))
    assert.match(
      patch,
      /- id: moss-visualize-skill\n\s+name: \.\/plugins\/moss-visualize-skill\/index\.mjs/)
    assert.ok(existsSync(join(profile, 'plugins/moss-visualize-skill/index.mjs')))
    assert.ok(existsSync(join(profile, 'plugins/moss-visualize-skill/visualize-skill.md')))
    assert.ok(
      patch.indexOf('id: moss-visualize-guidance') < patch.indexOf('id: moss-visualize-skill'))
    assert.ok(
      patch.indexOf('id: moss-visualize-skill') < patch.indexOf('id: dsh-visualize'))
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})
