#!/usr/bin/env node
/**
 * Install the `moss-web` DSH profile into $DSH_HOME/profiles/<profile>.
 *
 * The profile is stock DSH (`dsh-base` + `dsh-web-app`) plus the Moss Host
 * plugins. No DSH controller or client half is replaced; the Host-side
 * additions are `plugins/moss-attention`, `plugins/moss-model-router`,
 * `plugins/moss-runtime-plugin`,
 * `plugins/moss-tool-guard`, `plugins/moss-task-tools`, `plugins/moss-agent-tools`,
 * `plugins/moss-session-tools`, `plugins/moss-main-dispatch`, `plugins/moss-role-tools`,
 * `plugins/moss-session-prompt`, `plugins/moss-skillmaster`,
 * `plugins/moss-skillmaster-cards`, `plugins/moss-skillmaster-panel`,
 * `plugins/moss-visualize-guidance`, `plugins/moss-pending-interactions`,
 * `plugins/moss-visualize-skill`, `plugins/moss-attention-hooks`,
 * `plugins/moss-attention-approvals`, the workbench client, and the Android
 * notifications client.
 *
 * Usage:
 *   node web/src/install-profile.mjs \
 *     --dsh-root <DSH installation root> \
 *     --dsh-command-json '["dsh"]' \
 *     --home <DSH_HOME> \
 *     --profile moss-web \
 *     --source <this directory>
 *
 * The standard preset override is generated from the installed DSH
 * (`--dsh-command-json` first, then the bundle under `--dsh-root`); it closes
 * the skill roots and adds the model-scoped compaction policies. Install fails closed
 * when the source lacks `preset-standard`, `skill-filesystem`, or
 * `compaction-basic`, or when `compaction-basic` already has a config block.
 */
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import {
  cpSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync,
} from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))

function parse(argv) {
  const options = {}
  for (let i = 0; i < argv.length; i++) {
    const argument = argv[i]
    if (!argument.startsWith('--')) throw new Error(`unexpected argument: ${argument}`)
    const equals = argument.indexOf('=')
    if (equals > 2) options[argument.slice(0, equals)] = argument.slice(equals + 1)
    else options[argument] = argv[++i]
  }
  return options
}

/** Extract a top-level `- id: preset-standard` row from `dsh --dump-default-config`. */
function presetBlockFromDump(text) {
  const lines = text.split(/\r?\n/)
  const start = lines.findIndex(line => /^- id: preset-standard\s*$/.test(line))
  if (start < 0) return undefined
  let end = lines.length
  for (let i = start + 1; i < lines.length; i++) {
    if (/^- id: /.test(lines[i])) {
      end = i
      break
    }
  }
  return lines.slice(start, end).join('\n').trimEnd()
}

/** Extract `- id: preset-standard` from a shipped `standard.patch.yml` insert list. */
function presetBlockFromPatch(text) {
  const lines = text.split(/\r?\n/)
  const start = lines.findIndex(line => /^\s+- id: preset-standard\s*$/.test(line))
  if (start < 0) return undefined
  const indent = lines[start].match(/^\s*/)[0].length
  let end = lines.length
  for (let i = start + 1; i < lines.length; i++) {
    const line = lines[i]
    if (line.trim() === '') continue
    if (line.match(/^\s*/)[0].length < indent) {
      end = i
      break
    }
  }
  return lines.slice(start, end)
    .map(line => line.startsWith(' '.repeat(indent)) ? line.slice(indent) : line)
    .join('\n')
    .trimEnd()
}

// Token-meter prices messages with a fixed chars/4 heuristic while MiMo's
// real tokenizer measured about 1.94x denser on a production Moss session
// (mixed Chinese, JSON tool calls and retained reasoning). The default
// retainRatio 0.16 therefore kept ~32% of the real window; the absolute
// retainTokens below lands near 16% real tokens. maxTokens also caps the
// summary output below DSH's default so a checkpoint cannot grow unbounded.
const COMPACTION_POLICY = {
  retainTokens: 86016,
  maxTokens: 16384,
}

// v40：新会话默认 moss/auto，用户也可切 deepseek；三者共用同一保留预算，
// 避免默认模型变化绕过 v37/v38 的压缩策略。
const COMPACTION_TARGETS = [
  { provider: 'moss', model: 'auto' },
  { provider: 'deepseek', model: 'deepseek-flash' },
  { provider: 'xiaomi', model: 'mimo-v2.6-flash' },
]

/** Add the model-scoped compaction policy to the stock compaction-basic row. */
function setCompactionPolicy(block) {
  const lines = block.split('\n')
  const row = lines.findIndex(line => /^\s*- id: compaction-basic\s*$/.test(line))
  if (row < 0) throw new Error('standard preset has no compaction-basic row')
  const indent = lines[row].match(/^\s*/)[0]
  let next = lines.length
  for (let i = row + 1; i < lines.length; i++) {
    const line = lines[i]
    if (line.trim() === '') continue
    if (line.match(/^\s*/)[0].length <= indent.length) {
      next = i
      break
    }
  }
  if (lines.slice(row + 1, next).some(line => /^\s*config\s*:/.test(line))) {
    throw new Error('standard preset compaction-basic already has config; review before overriding')
  }
  const child = `${indent}  `
  const policies = []
  for (const target of COMPACTION_TARGETS) {
    policies.push(
      `${child}    - provider: ${target.provider}`,
      `${child}      model: ${target.model}`,
      `${child}      retainTokens: ${COMPACTION_POLICY.retainTokens}`,
      `${child}      maxTokens: ${COMPACTION_POLICY.maxTokens}`)
  }
  lines.splice(next, 0, `${child}config:`, `${child}  modelPolicies:`, ...policies)
  return lines.join('\n')
}

/** Turn the stock preset into the one override Moss needs. */
function customizeStandardPreset(block) {
  return setCompactionPolicy(setIncludeDefaultRoots(block))
}

/** Close personal/project skill roots on the stock skill-filesystem row. */
function setIncludeDefaultRoots(block) {
  const lines = block.split('\n')
  const skill = lines.findIndex(line => /^\s*- id: skill-filesystem\s*$/.test(line))
  if (skill < 0) throw new Error('standard preset has no skill-filesystem row')
  const config = lines.findIndex((line, i) => i > skill && /^\s*config:\s*$/.test(line))
  if (config < 0) throw new Error('skill-filesystem row has no config block')
  let next = lines.length
  for (let i = config + 1; i < lines.length; i++) {
    if (/^\s*- id: /.test(lines[i]) || /^- id: /.test(lines[i])) {
      next = i
      break
    }
  }
  const existing = lines.findIndex((line, i) =>
    i > config && i < next && /^\s*includeDefaultRoots\s*:/.test(line))
  if (existing >= 0) {
    const indent = lines[existing].match(/^\s*/)[0]
    lines[existing] = `${indent}includeDefaultRoots: false`
    return lines.join('\n')
  }
  const custom = lines.findIndex((line, i) =>
    i > config && i < next && /^\s*customSkillDirs:\s*$/.test(line))
  if (custom < 0) throw new Error('skill-filesystem config has no customSkillDirs anchor')
  const indent = lines[custom].match(/^\s*/)[0]
  lines.splice(custom, 0, `${indent}includeDefaultRoots: false`)
  return lines.join('\n')
}

/**
 * Read the shipped standard preset from the installed DSH, not from a copy in
 * this repository. Prefer `dsh --dump-default-config` (bundle layers only), then the
 * installed package file, then fail closed.
 */
function standardPresetOverride(options, home, profile) {
  const attempts = []
  if (options['--dsh-command-json']) {
    let block
    try {
      const command = JSON.parse(options['--dsh-command-json'])
      if (!Array.isArray(command) || command.length === 0) throw new Error('empty command')
      const dump = execFileSync(command[0], [...command.slice(1), '--profile', profile, '--dump-default-config'], {
        env: { ...process.env, DSH_HOME: home },
        encoding: 'utf8',
        maxBuffer: 32 * 1024 * 1024,
        stdio: ['ignore', 'pipe', 'pipe'],
      })
      block = presetBlockFromDump(dump)
      if (block === undefined) attempts.push('dump had no preset-standard row')
    } catch (error) {
      attempts.push(`dsh --dump-default-config failed: ${error.message}`)
    }
    if (block !== undefined) return customizeStandardPreset(block)
  }
  if (options['--dsh-root']) {
    const root = resolve(options['--dsh-root'])
    const candidates = [
      join(root, 'node_modules', '@deepseek-ai', 'dsh-web-app', 'presets', 'standard.patch.yml'),
      join(root, '..', '@deepseek-ai', 'dsh-web-app', 'presets', 'standard.patch.yml'),
      join(root, '..', 'dsh-web-app', 'presets', 'standard.patch.yml'),
    ]
    try {
      const require = createRequire(join(root, 'package.json'))
      candidates.push(join(
        dirname(require.resolve('@deepseek-ai/dsh-web-app/package.json')),
        'presets', 'standard.patch.yml'))
    } catch {
      // The layout may not expose the bundle through require.
    }
    for (const candidate of candidates) {
      if (!existsSync(candidate)) continue
      const block = presetBlockFromPatch(readFileSync(candidate, 'utf8'))
      if (block !== undefined) return customizeStandardPreset(block)
      attempts.push(`${candidate} had no preset-standard row`)
    }
    attempts.push(`no standard preset under ${root}`)
  }
  throw new Error(`cannot generate the standard preset override: ${attempts.join('; ')}`)
}

const options = parse(process.argv.slice(2))
const home = resolve(options['--home'] ?? '')
const profile = options['--profile'] ?? 'moss-web'
const source = resolve(options['--source'] ?? here)

if (!/^[A-Za-z0-9._-]+$/.test(profile) || profile === '.' || profile === '..') {
  console.error(`invalid profile name: ${profile}`)
  process.exit(2)
}

if (!options['--home']) {
  console.error('usage: install-profile.mjs --home <dsh-home> --profile <name> --source <dir>')
  process.exit(2)
}

const profileDir = join(home, 'profiles', profile)
const pluginsDir = join(profileDir, 'plugins')
mkdirSync(pluginsDir, { recursive: true })

// The host runs DSH 0.2.3-alpha.3. Pin the profile's DSH packages to the same
// version and let pnpm install @nagi-ovo/dsh-visualize's peers; without the
// explicit overrides pnpm resolves some peers to 0.3.0 prereleases and the
// plugin cannot import them. The overrides must live in pnpm-workspace.yaml:
// pnpm 11+ no longer reads package.json#pnpm and only warns about the field.
const workspaceYaml = [
  'packages:',
  '  - .',
  '',
  'nodeLinker: hoisted',
  'autoInstallPeers: true',
  '# pnpm 11+ treats an unapproved dependency build script as a failure by',
  '# default. DSH 0.2.3 does not need protobufjs\'s postinstall, and the profile',
  '# install is non-interactive, so keep ignored builds non-fatal.',
  'strictDepBuilds: false',
  '',
  'overrides:',
  // cordis/schemastery 不钉：让 pnpm 按 DSH bundles 的 `~4.2.0-alpha.2` /
  // `~3.20.0-alpha.2` 解析，和 Host 自己装到的 4.2.0 / 3.20.0 保持一致，
  // 避免插件拿到第二份 cordis。
  '  "@deepseek-ai/dsh-fs": 0.2.3-alpha.3',
  '  "@deepseek-ai/dsh-llm": 0.2.3-alpha.3',
  '  "@deepseek-ai/dsh-sandbox-policy": 0.2.3-alpha.3',
  '  "@deepseek-ai/dsh-session": 0.2.3-alpha.3',
  '  "@deepseek-ai/dsh-skill": 0.2.3-alpha.3',
  '  "@deepseek-ai/dsh-tools": 0.2.3-alpha.3',
  '',
].join('\n')
writeFileSync(join(profileDir, 'package.json'), `${JSON.stringify({
  name: `dsh-profile-${profile}`,
  private: true,
  // .moss-deps 只哈希 package.json（bootstrap/deploy/host-check/portal 同此
  // 契约）。把 workspace 文件的内容摘要写进 package.json，任何 overrides
  // 变化都会改变 marker，bootstrap 才会重装，不需要人工 bump。
  mossProfileWorkspaceDigest: createHash('sha256').update(workspaceYaml).digest('hex'),
  dependencies: {
    '@deepseek-ai/dsh-llm-pi-ai': '0.2.3-alpha.3',
    '@nagi-ovo/dsh-visualize': '0.1.11',
  },
  dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
}, null, 2)}\n`)
writeFileSync(join(profileDir, 'pnpm-workspace.yaml'), workspaceYaml)
writeFileSync(join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n')

// 部署值在安装时写进插件副本：客户端 bundle 不能 import Host 的
// schemastery（profile 的解析路径不保证有它），所以不走 config sync。
const consoleUrl = process.env.MOSS_SKILLMASTER_CONSOLE_URL || 'https://console.skillmasterai.com/'
if (/[\r\n]/.test(consoleUrl)) {
  throw new Error('MOSS_SKILLMASTER_CONSOLE_URL 不能包含换行')
}

for (const plugin of [
  'moss-attention', 'moss-model-router', 'moss-runtime-plugin', 'moss-tool-guard',
  'moss-task-tools', 'moss-agent-tools', 'moss-session-tools', 'moss-main-dispatch',
  'moss-role-tools', 'moss-session-prompt',
  'moss-visualize-guidance', 'moss-visualize-skill', 'moss-confirmations',
  'moss-pending-interactions', 'moss-attention-hooks',
  'moss-attention-approvals', 'moss-workbench-client', 'moss-local-session-client', 'moss-notifications-client',
  'moss-mobile-ui', 'moss-skillmaster', 'moss-skillmaster-cards',
  'moss-skillmaster-panel', 'moss-web-search',
]) {
  const pluginDir = join(pluginsDir, plugin)
  // Swap the directory in one rename so a running Host never loads a
  // half-written plugin; the old tree is removed after the swap.
  const staging = join(pluginsDir, `.${plugin}.new-${process.pid}`)
  const backup = join(pluginsDir, `.${plugin}.old-${process.pid}`)
  rmSync(staging, { recursive: true, force: true })
  mkdirSync(staging, { recursive: true })
  const singleFile = join(source, `${plugin}.mjs`)
  if (existsSync(singleFile)) {
    cpSync(singleFile, join(staging, 'index.mjs'))
    // 插件目录只打包单文件；共享的信封与 Assignment 客户端要随插件一起复制。
    for (const helper of ['moss-envelope.mjs', 'moss-assignment-client.mjs']) {
      const helperPath = join(source, helper)
      if (existsSync(helperPath)) cpSync(helperPath, join(staging, helper))
    }
  } else {
    // A client-capable package keeps its package.json and browser bundle
    // beside the Host half; DSH's client scan reads them from there.
    cpSync(join(source, plugin), staging, { recursive: true })
  }
  rmSync(backup, { recursive: true, force: true })
  if (existsSync(pluginDir)) renameSync(pluginDir, backup)
  try {
    renameSync(staging, pluginDir)
  } catch (error) {
    // 第二次 rename 失败时把旧树放回去，别让 profile 少一个插件目录。
    if (existsSync(backup)) renameSync(backup, pluginDir)
    throw error
  }
  rmSync(backup, { recursive: true, force: true })
}

const panelClient = join(pluginsDir, 'moss-skillmaster-panel', 'client.js')
if (existsSync(panelClient)) {
  const escaped = consoleUrl.replaceAll('\\', '\\\\').replaceAll("'", "\\'")
  writeFileSync(panelClient, readFileSync(panelClient, 'utf8')
    // Function replacement: a URL containing `$&`/`` $` `` must stay literal.
    .replace(/const DEFAULT_URL = '[^']*'/, () => `const DEFAULT_URL = '${escaped}'`))
}

// The stock `preset-standard` is generated from the installed DSH at install
// time and appended as a complete override. Only skill-filesystem's
// includeDefaultRoots and compaction-basic's model policy change; shipping
// this repo's copy would silently fork the preset every DSH upgrade, and
// merging into the base patch keeps the override in the same file DSH composes.
const override = standardPresetOverride(options, home, profile)
// Read the checked-in template so the rows stay in one place, then swap the
// complete patch in with one rename. A half-written profile would briefly
// re-open the personal/project skill roots for any Host that starts meanwhile.
const template = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
const patchPath = join(profileDir, 'cordis.patch.yml')
const stagedPatch = `${patchPath}.new-${process.pid}`
writeFileSync(stagedPatch, [
  template,
  '',
  '# generated from the installed standard preset; only skill-filesystem and compaction-basic differ.',
  override,
  '',
].join('\n'))
renameSync(stagedPatch, patchPath)
console.log(`moss web: profile ${profile} installed at ${profileDir}`)
