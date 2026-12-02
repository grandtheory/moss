#!/usr/bin/env node
/**
 * Install the `moss-web` DSH profile into $DSH_HOME/profiles/<profile>.
 *
 * The profile keeps the unmodified DSH client halves for the two Host rows we
 * replace: DSH's client module scan registers a browser module by the package
 * name found in the row's manifest, so each local plugin ships a package.json
 * with the original package name plus a byte-identical copy of that package's
 * compiled `lib/client.js`.
 *
 * Usage:
 *   node web/src/install-profile.mjs \
 *     --dsh-root <DSH installation root> \
 *     --home <DSH_HOME> \
 *     --profile moss-web \
 *     --source <this directory>
 */
import { cpSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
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
const dshRoot = resolve(options['--dsh-root'] ?? '')
const home = resolve(options['--home'] ?? '')
const profile = options['--profile'] ?? 'moss-web'
const source = resolve(options['--source'] ?? here)

if (!options['--dsh-root'] || !options['--home']) {
  console.error('usage: install-profile.mjs --dsh-root <root> --home <dsh-home> --profile <name> --source <dir>')
  process.exit(2)
}

function resolveClient(packageName) {
  const candidates = [
    join(dshRoot, 'packages', ...packageName.replace('@deepseek-ai/', '').split('/'), 'lib', 'client.js'),
    join(dshRoot, 'node_modules', packageName, 'lib', 'client.js'),
  ]
  if (packageName === '@deepseek-ai/dsh-api-session-controller') {
    candidates.unshift(join(dshRoot, 'packages/api/session-controller/lib/client.js'))
  }
  if (packageName === '@deepseek-ai/dsh-api-workspace-controller') {
    candidates.unshift(join(dshRoot, 'packages/api/workspace-controller/lib/client.js'))
  }
  const found = candidates.find(candidate => existsSync(candidate))
  if (found === undefined) {
    throw new Error(`cannot find ${packageName}/lib/client.js under ${dshRoot}; set --dsh-root to the DSH installation`)
  }
  return found
}

function writePlugin(target, sourceFile, manifest, client) {
  rmSync(target, { recursive: true, force: true })
  mkdirSync(join(target), { recursive: true })
  cpSync(join(source, sourceFile), join(target, 'index.ts'))
  writeFileSync(join(target, 'package.json'), `${JSON.stringify(manifest, null, 2)}\n`)
  cpSync(resolveClient(client), join(target, 'client.js'))
}

const profileDir = join(home, 'profiles', profile)
const pluginsDir = join(profileDir, 'plugins')
mkdirSync(pluginsDir, { recursive: true })

writeFileSync(join(profileDir, 'package.json'), `${JSON.stringify({
  name: `dsh-profile-${profile}`,
  private: true,
  dependencies: {},
  dsh: { profile: { bundles: ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'] } },
}, null, 2)}\n`)
writeFileSync(join(profileDir, 'pnpm-workspace.yaml'), 'packages:\n  - .\n\nnodeLinker: hoisted\nautoInstallPeers: false\n')
writeFileSync(join(profileDir, 'cordis.yml'), '# Composed from bundle patches and cordis.patch.yml; do not edit.\n[]\n')

writePlugin(
  join(pluginsDir, 'moss-session-controller'),
  'moss-session-controller.ts',
  {
    name: '@deepseek-ai/dsh-api-session-controller',
    version: '0.0.0-moss',
    private: true,
    type: 'module',
    exports: { '.': './index.ts', './client': './client.js' },
    dsh: {
      client: {
        external: ['@deepseek-ai/dsh-api-gateway/client'],
        inject: ['@deepseek-ai/dsh-api-gateway', '@deepseek-ai/dsh-client-file-upload'],
        platform: 'web',
      },
    },
  },
  '@deepseek-ai/dsh-api-session-controller',
)

writePlugin(
  join(pluginsDir, 'moss-workspace-controller'),
  'moss-workspace-controller.ts',
  {
    name: '@deepseek-ai/dsh-api-workspace-controller',
    version: '0.0.0-moss',
    private: true,
    type: 'module',
    exports: { '.': './index.ts', './client': './client.js' },
    dsh: {
      client: {
        external: ['@deepseek-ai/dsh-api-gateway/client'],
        inject: ['@deepseek-ai/dsh-api-gateway', '@deepseek-ai/dsh-client-connection'],
        platform: 'web',
      },
    },
  },
  '@deepseek-ai/dsh-api-workspace-controller',
)

// Read the checked-in template so the rows stay in one place.
const template = readFileSync(join(source, 'cordis.patch.yml'), 'utf8')
writeFileSync(join(profileDir, 'cordis.patch.yml'), template)
console.log(`moss web: profile ${profile} installed at ${profileDir}`)
