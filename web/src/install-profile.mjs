#!/usr/bin/env node
/**
 * Install the `moss-web` DSH profile into $DSH_HOME/profiles/<profile>.
 *
 * The profile is stock DSH (`dsh-base` + `dsh-web-app`) plus the Moss runtime
 * plugin. No DSH controller or client half is replaced; the only Host-side
 * addition is `plugins/moss-runtime-plugin/index.mjs`.
 *
 * Usage:
 *   node web/src/install-profile.mjs \
 *     --dsh-root <DSH installation root> \
 *     --home <DSH_HOME> \
 *     --profile moss-web \
 *     --source <this directory>
 */
import { cpSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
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
  },
  dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
}, null, 2)}\n`)
writeFileSync(join(profileDir, 'pnpm-workspace.yaml'), 'packages:\n  - .\n\nnodeLinker: hoisted\nautoInstallPeers: false\n')
writeFileSync(join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n')

for (const plugin of ['moss-runtime-plugin', 'moss-tool-guard']) {
  const pluginDir = join(pluginsDir, plugin)
  rmSync(pluginDir, { recursive: true, force: true })
  mkdirSync(pluginDir, { recursive: true })
  cpSync(join(source, `${plugin}.mjs`), join(pluginDir, 'index.mjs'))
}

// Read the checked-in template so the rows stay in one place.
const template = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
writeFileSync(join(profileDir, 'cordis.patch.yml'), template)
console.log(`moss web: profile ${profile} installed at ${profileDir}`)
