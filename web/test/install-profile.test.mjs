import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = join(here, '../src')
const dshRoot = join(here, 'fixtures/dsh-root')

test('the Moss profile defaults Work details to compact so reasoning previews stay hidden', () => {
  const patch = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
  assert.match(patch, /- id: ui-chat\n\s+config:\n\s+transcriptView: compact/m)
})

test('the Moss profile declares that MiMo accepts unsigned thinking', () => {
  const patch = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
  const xiaomi = patch.slice(patch.indexOf('xiaomi:'), patch.indexOf('models:', patch.indexOf('xiaomi:')))
  assert.match(xiaomi, /compat:\n\s+allowEmptySignature: true/)
})

test('v40 profile declares DeepSeek, defaults to moss/auto, and installs the router plugin', () => {
  const patch = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
  const start = patch.indexOf('      deepseek:')
  assert.ok(start > 0, 'deepseek provider missing')
  const deepseek = patch.slice(start, patch.indexOf('- id: llm-deepseek', start))
  assert.match(deepseek, /apiKeyEnv: DEEPSEEK_API_KEY/)
  assert.match(deepseek, /api: anthropic-messages/)
  assert.match(deepseek, /baseURL: https:\/\/api\.deepseek\.com\/anthropic/)
  assert.match(deepseek, /compat:\n\s+allowEmptySignature: true/)
  assert.match(deepseek, /id: deepseek-flash/)
  assert.match(deepseek, /name: DeepSeek V4\.1 Flash/)
  assert.match(deepseek, /contextWindow: 1000000/)

  const defaultModel = patch.slice(patch.indexOf('- id: agent-default-model'))
  assert.match(defaultModel, /provider: moss\n\s+model: auto/)
  assert.match(patch, /- id: moss-model-router\n\s+name: \.\/plugins\/moss-model-router\/index\.mjs/)
  assert.doesNotMatch(patch, /providers:\n[\s\S]*?      moss:/)
})

test('install-profile copies the vendored mobile UI and its patch row', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-mobile-profile-'))
  try {
    execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--dsh-root', dshRoot,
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
    assert.ok(existsSync(join(profile, 'plugins/moss-model-router/index.mjs')),
      'model router plugin is missing')
    assert.ok(existsSync(join(sessionTools, 'index.mjs')), 'session tools are missing')
    assert.ok(existsSync(join(sessionTools, 'moss-envelope.mjs')),
      'shared envelope helper is missing')
    assert.ok(existsSync(join(sessionTools, 'moss-assignment-client.mjs')),
      'shared assignment client is missing')
    assert.ok(existsSync(join(profile, 'plugins/moss-main-dispatch/index.mjs')),
      'main dispatch plugin is missing')
    assert.ok(existsSync(join(profile, 'plugins/moss-main-dispatch/moss-envelope.mjs')),
      'main dispatch envelope helper is missing')
    assert.ok(existsSync(join(profile, 'plugins/moss-pending-interactions/index.mjs')),
      'pending interactions plugin is missing')

    const patch = readFileSync(join(profile, 'cordis.patch.yml'), 'utf8')
    assert.match(patch, /id: dsh-web-mobile/)
    assert.match(patch, /plugins\/moss-mobile-ui\/index\.mjs/)
    assert.match(patch, /id: moss-session-tools/)
    assert.match(patch, /- id: moss-model-router\n\s+name: \.\/plugins\/moss-model-router\/index\.mjs/)
    assert.match(patch, /plugins\/moss-session-tools\/index\.mjs/)
    assert.match(patch, /- id: moss-main-dispatch\n\s+name: \.\/plugins\/moss-main-dispatch\/index\.mjs/)
    assert.match(patch,
      /- id: moss-pending-interactions\n\s+name: \.\/plugins\/moss-pending-interactions\/index\.mjs/)
    assert.ok(patch.indexOf('id: moss-main-dispatch') > patch.indexOf('id: moss-session-tools'))
    assert.ok(patch.indexOf('id: moss-pending-interactions')
      < patch.indexOf('id: moss-attention-hooks'))
    assert.ok(patch.indexOf('id: moss-pending-interactions')
      < patch.indexOf('id: moss-attention-approvals'))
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
      '--dsh-root', dshRoot,
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
    ], { stdio: 'pipe' })

    const profile = join(home, 'profiles/moss-web')
    const pkg = JSON.parse(readFileSync(join(profile, 'package.json'), 'utf8'))
    assert.equal(pkg.dependencies['@nagi-ovo/dsh-visualize'], '0.1.11')
    assert.equal(pkg.dependencies['@deepseek-ai/dsh-llm-pi-ai'], '0.2.3-alpha.3')
    // pnpm 11+ ignores package.json#pnpm, so overrides must stay in the
    // workspace file; asserting them in package.json would pass while the
    // real install resolved visualize's peers to 0.3.0 prereleases.
    assert.equal(pkg.pnpm, undefined)
    const workspace = readFileSync(join(profile, 'pnpm-workspace.yaml'), 'utf8')
    assert.match(workspace, /^autoInstallPeers: true$/m)
    assert.match(workspace, /^overrides:$/m)
    assert.match(workspace, /^ {2}"@deepseek-ai\/dsh-tools": 0\.2\.3-alpha\.3$/m)
    // cordis/schemastery must track whatever the Host's DSH bundles resolve;
    // pinning them here would give plugins a second copy.
    const overrides = workspace.split(/^overrides:$/m)[1] ?? ''
    assert.doesNotMatch(overrides, /cordis|schemastery/)
    // .moss-deps hashes package.json only, so the workspace digest must live
    // there; otherwise an overrides-only change would not trigger a reinstall.
    assert.equal(
      pkg.mossProfileWorkspaceDigest,
      createHash('sha256').update(workspace).digest('hex'))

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

test('install-profile installs SkillMaster and generates the standard preset override', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-skillmaster-profile-'))
  try {
    execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--dsh-root', dshRoot,
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
    ], {
      stdio: 'pipe',
      env: { ...process.env, MOSS_SKILLMASTER_CONSOLE_URL: 'https://console.example.test/' },
    })

    const profile = join(home, 'profiles/moss-web')
    assert.ok(existsSync(join(profile, 'plugins/moss-skillmaster/index.mjs')))
    assert.ok(existsSync(join(profile, 'plugins/moss-skillmaster-cards/client.js')))
    assert.ok(existsSync(join(profile, 'plugins/moss-skillmaster-panel/client.js')))
    assert.ok(existsSync(join(profile, 'plugins/moss-web-search/index.mjs')))

    const patch = readFileSync(join(profile, 'cordis.patch.yml'), 'utf8')
    assert.match(patch, /plugins\/moss-skillmaster\/index\.mjs/)
    assert.match(patch, /plugins\/moss-skillmaster-cards\/index\.mjs/)
    assert.match(patch, /plugins\/moss-skillmaster-panel\/index\.mjs/)
    assert.equal((patch.match(/plugins\/moss-web-search\/index\.mjs/g) ?? []).length, 2)
    assert.match(patch, /search: true/)

    // 部署 URL 写进插件副本的 client.js；源码保持生产默认。
    const panelClient = readFileSync(join(profile, 'plugins/moss-skillmaster-panel/client.js'), 'utf8')
    assert.match(panelClient, /const DEFAULT_URL = 'https:\/\/console\.example\.test\/'/)
    assert.match(readFileSync(join(source, 'moss-skillmaster-panel/client.js'), 'utf8'),
      /const DEFAULT_URL = 'https:\/\/console\.skillmasterai\.com\/'/)

    // 完整 override 只出现一次，且只改 skill-filesystem 默认根与 compaction-basic 策略。
    assert.equal((patch.match(/^- id: preset-standard$/gm) ?? []).length, 1)
    const override = patch.slice(patch.indexOf('- id: preset-standard'))
    assert.match(override, /- id: skill-filesystem[\s\S]*?includeDefaultRoots: false/)
    assert.match(override, /customSkillDirs:\n\s+- \/opt\/dsh\/node_modules\/@deepseek-ai\/dsh-agent-preset\/skills/)
    assert.doesNotMatch(override, /includeDefaultRoots: true/)
    assert.ok(override.includes([
      "          - id: compaction-basic",
      "            name: '@deepseek-ai/dsh-compaction-basic'",
      "            config:",
      "              modelPolicies:",
      "                - provider: moss",
      "                  model: auto",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
      "                - provider: deepseek",
      "                  model: deepseek-flash",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
      "                - provider: xiaomi",
      "                  model: mimo-v2.6-flash",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
      "          - id: command-compact",
    ].join('\n')))
    // 源 preset 的插件行一个都不能在生成时丢掉。
    for (const plugin of ['persona', 'tool-bash', 'compaction-basic', 'skill-filesystem', 'tool-skill']) {
      assert.match(override, new RegExp(`- id: ${plugin}\\b`))
    }
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('a reinstall derives the override from the stock preset, not the previous patch', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-preset-refresh-'))
  const log = join(home, 'dsh-args.log')
  try {
    const fake = join(home, 'fake-dsh.mjs')
    writeFileSync(fake, [
      "import { appendFileSync } from 'node:fs'",
      'const args = process.argv.slice(2)',
      'appendFileSync(process.env.FAKE_DSH_LOG, `${JSON.stringify(args)}\\n`)',
      "const stale = args.includes('--dump-config') && !args.includes('--dump-default-config')",
      'const plugin = stale ? "stale-plugin" : "fresh-plugin"',
      'console.log([',
      '  "- id: preset-standard",',
      '  "  name: \'@deepseek-ai/dsh-agent-preset\'",',
      '  "  config:",',
      '  "    id: standard",',
      '  "    plugins:",',
      '  `      - id: ${plugin}`,',
      '  "        name: \'@deepseek-ai/dsh-test\'",',
      '  "      - id: skill-filesystem",',
      '  "        name: \'@deepseek-ai/dsh-skill-filesystem\'",',
      '  "        config:",',
      '  "          customSkillDirs:",',
      '  "            - /tmp/skills",',
      '  "      - id: compaction",',
      '  "        name: cordis:group",',
      '  "        config:",',
      '  "          - id: compaction-basic",',
      '  "            name: \'@deepseek-ai/dsh-compaction-basic\'",',
      '].join("\\n"))',
    ].join('\n'))
    const command = JSON.stringify([process.execPath, fake])
    const run = () => execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
      '--dsh-command-json', command,
    ], { stdio: 'pipe', env: { ...process.env, FAKE_DSH_LOG: log } })
    run()
    run()
    const patch = readFileSync(join(home, 'profiles/moss-web/cordis.patch.yml'), 'utf8')
    assert.match(patch, /- id: fresh-plugin/)
    assert.doesNotMatch(patch, /- id: stale-plugin/)
    assert.match(patch, /- id: skill-filesystem[\s\S]*?includeDefaultRoots: false/)
    assert.ok(patch.includes([
      "          - id: compaction-basic",
      "            name: '@deepseek-ai/dsh-compaction-basic'",
      "            config:",
      "              modelPolicies:",
      "                - provider: moss",
      "                  model: auto",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
      "                - provider: deepseek",
      "                  model: deepseek-flash",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
      "                - provider: xiaomi",
      "                  model: mimo-v2.6-flash",
      "                  retainTokens: 86016",
      "                  maxTokens: 16384",
    ].join('\n')))
    const calls = readFileSync(log, 'utf8').trim().split('\n').map(line => JSON.parse(line))
    assert.equal(calls.length, 2)
    for (const args of calls) {
      assert.ok(args.includes('--dump-default-config'), args.join(' '))
      assert.ok(!args.includes('--dump-config'), args.join(' '))
    }
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('install-profile fails closed when the standard preset has no compaction-basic row', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-preset-no-compaction-'))
  try {
    const fake = join(home, 'fake-dsh.mjs')
    writeFileSync(fake, [
      'console.log([',
      '  "- id: preset-standard",',
      '  "  name: \'@deepseek-ai/dsh-agent-preset\'",',
      '  "  config:",',
      '  "    plugins:",',
      '  "      - id: skill-filesystem",',
      '  "        name: \'@deepseek-ai/dsh-skill-filesystem\'",',
      '  "        config:",',
      '  "          customSkillDirs:",',
      '  "            - /tmp/skills",',
      '].join("\\n"))',
    ].join('\n'))
    assert.throws(() => execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
      '--dsh-command-json', JSON.stringify([process.execPath, fake]),
    ], { stdio: 'pipe' }), /compaction-basic/)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('install-profile fails closed when compaction-basic already has any config form', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-preset-compaction-config-'))
  try {
    const fake = join(home, 'fake-dsh.mjs')
    writeFileSync(fake, [
      'console.log([',
      '  "- id: preset-standard",',
      '  "  name: \'@deepseek-ai/dsh-agent-preset\'",',
      '  "  config:",',
      '  "    plugins:",',
      '  "      - id: skill-filesystem",',
      '  "        name: \'@deepseek-ai/dsh-skill-filesystem\'",',
      '  "        config:",',
      '  "          customSkillDirs:",',
      '  "            - /tmp/skills",',
      '  "      - id: compaction-basic",',
      '  "        name: \'@deepseek-ai/dsh-compaction-basic\'",',
      '  "        config: {}",',
      '].join("\\n"))',
    ].join('\n'))
    assert.throws(() => execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
      '--dsh-command-json', JSON.stringify([process.execPath, fake]),
    ], { stdio: 'pipe' }), /already has config/)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})

test('a dump preset transform failure does not fall back to --dsh-root', () => {
  const home = mkdtempSync(join(tmpdir(), 'moss-preset-no-fallback-'))
  try {
    const fake = join(home, 'fake-dsh.mjs')
    writeFileSync(fake, [
      'console.log([',
      '  "- id: preset-standard",',
      '  "  name: \'@deepseek-ai/dsh-agent-preset\'",',
      '  "  config:",',
      '  "    plugins:",',
      '  "      - id: skill-filesystem",',
      '  "        name: \'@deepseek-ai/dsh-skill-filesystem\'",',
      '  "        config:",',
      '  "          customSkillDirs:",',
      '  "            - /tmp/skills",',
      '].join("\\n"))',
    ].join('\n'))
    assert.throws(() => execFileSync('node', [
      join(source, 'install-profile.mjs'),
      '--dsh-root', dshRoot,
      '--dsh-command-json', JSON.stringify([process.execPath, fake]),
      '--home', home,
      '--profile', 'moss-web',
      '--source', source,
    ], { stdio: 'pipe' }), /compaction-basic/)
  } finally {
    rmSync(home, { recursive: true, force: true })
  }
})
