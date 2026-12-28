import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(join(here, '../src/moss-local-session-client/client.js'), 'utf8')

function loadClient() {
  let definition
  const window = { __ModuleLoader__: { load(candidate) { definition = candidate } } }
  new Function('window', source)(window)
  assert.ok(definition, 'client bundle did not register a module')
  assert.equal(definition.id, '@moss/local-session-client')
  const react = {
    createElement: (type, props, ...children) => ({ type, props, children }),
    useEffect: () => {},
    useSyncExternalStore: (_subscribe, getSnapshot) => getSnapshot(),
  }
  const module = definition.factory(name => {
    if (name === 'react') return react
    throw new Error(`unexpected require: ${name}`)
  })
  return { module, meta: definition.meta }
}

test('local session client injects remote session and workspaceFiles namespaces', () => {
  const { module } = loadClient()
  assert.ok(module.inject.includes('remote'))
  assert.ok(module.inject.includes('remote.session'))
  assert.ok(module.inject.includes('remote.workspaceFiles'))
})

test('local file tree css hides only the path header, not every file entry', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(css.includes('html[data-moss-local-session] [data-files-path="true"]{display:none!important}'))
  assert.ok(!/(^|[^"])html\[data-moss-local-session\] \[data-files-path\]\{display:none/.test(css))
})

test('local node bar overlay does not intercept sidebar toolbar clicks', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(/\.mw-local-node-bar-overlay\{[^}]*pointer-events:none/.test(css))
  assert.ok(source.includes("pointerEvents: 'none'"))
})

test('local file panel hides the native open-in-app action', () => {
  const { meta } = loadClient()
  const css = meta().stylesheets['moss-local-session.css'].text()
  assert.ok(css.includes('html[data-moss-local-session] [data-slot="sidebar.right.tab.files.actions"] [data-plugin="@deepseek-ai/dsh-client-ui-open-in-app"]{display:none!important}'))
})
