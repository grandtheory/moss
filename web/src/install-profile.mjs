#!/usr/bin/env node
/**
 * Install the `moss-web` DSH profile into $DSH_HOME/profiles/<profile>.
 *
 * The profile is stock DSH (`dsh-base` + `dsh-web-app`) plus the Moss Host
 * plugins. No DSH controller or client half is replaced; the Host-side
 * additions are `plugins/moss-attention`, `plugins/moss-runtime-plugin`,
 * `plugins/moss-tool-guard`, `plugins/moss-task-tools`, `plugins/moss-agent-tools`,
 * `plugins/moss-role-tools`, `plugins/moss-session-prompt`,
 * `plugins/moss-visualize-guidance`, `plugins/moss-visualize-skill`,
 * `plugins/moss-attention-hooks`, `plugins/moss-attention-approvals` and the
 * workbench client.
 *
 * Usage:
 *   node web/src/install-profile.mjs \
 *     --dsh-root <DSH installation root> \
 *     --home <DSH_HOME> \
 *     --profile moss-web \
 *     --source <this directory>
 */
import {
  cpSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync,
} from 'node:fs'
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

writeFileSync(join(profileDir, 'package.json'), `${JSON.stringify({
  name: `dsh-profile-${profile}`,
  private: true,
  dependencies: {
    '@deepseek-ai/dsh-llm-pi-ai': '0.2.3-alpha.2',
    '@nagi-ovo/dsh-visualize': '0.1.11',
  },
  dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
}, null, 2)}\n`)
writeFileSync(join(profileDir, 'pnpm-workspace.yaml'), [
  'packages:',
  '  - .',
  '',
  'nodeLinker: hoisted',
  'autoInstallPeers: false',
  '# pnpm 11+ treats an unapproved dependency build script as a failure by',
  '# default. DSH 0.2.3 does not need protobufjs\'s postinstall, and the profile',
  '# install is non-interactive, so keep ignored builds non-fatal.',
  'strictDepBuilds: false',
  '',
].join('\n'))
writeFileSync(join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n')

for (const plugin of [
  'moss-attention', 'moss-runtime-plugin', 'moss-tool-guard',
  'moss-task-tools', 'moss-agent-tools', 'moss-session-tools', 'moss-role-tools',
  'moss-session-prompt',
  'moss-visualize-guidance', 'moss-visualize-skill',
  'moss-attention-hooks',
  'moss-attention-approvals', 'moss-workbench-client', 'moss-mobile-ui',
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

// Read the checked-in template so the rows stay in one place.
const template = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
writeFileSync(join(profileDir, 'cordis.patch.yml'), template)
console.log(`moss web: profile ${profile} installed at ${profileDir}`)
