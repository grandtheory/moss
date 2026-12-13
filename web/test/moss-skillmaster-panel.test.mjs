import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { test } from 'node:test'

const here = dirname(fileURLToPath(import.meta.url))

/** Load the browser bundle once; its factory only needs a React-shaped stub. */
let module
let spec
globalThis.window = {
  __ModuleLoader__: {
    load(loaded) {
      spec = loaded
    },
  },
}
try {
  await import(`${pathToFileURL(join(here, '../src/moss-skillmaster-panel/client.js')).href}?t=${Date.now()}`)
  module = spec.factory(name => {
    assert.equal(name, 'react')
    return {
      createElement: () => null,
      useEffect: () => {},
      useState: value => [value, () => {}],
    }
  })
} finally {
  delete globalThis.window
}

test('the panel id and sidebar order stay stable', () => {
  const registrations = []
  const ctx = {
    slots: {
      inject: (_name, create) => create(),
      register: (options, component) => {
        registrations.push({ options, component })
        return () => {}
      },
    },
  }
  module.apply(ctx)

  const sidebar = registrations.find(entry => entry.options.name === 'sidebar.panellist')
  assert.ok(sidebar)
  assert.equal(sidebar.options.id, 'moss-skillmaster')
  assert.equal(sidebar.options.order, 30)
  assert.equal(sidebar.options.label(), 'SkillMaster')
  assert.equal(typeof sidebar.component, 'function')

  const main = registrations.find(entry => entry.options.name === 'main')
  assert.ok(main)
  assert.equal(main.options.key, 'moss-skillmaster')
  assert.equal(typeof main.component, 'function')
  assert.deepEqual(module.inject, ['slots'])
})

test('the source bundle defaults to the production console', () => {
  const client = readFileSync(new URL('../src/moss-skillmaster-panel/client.js', import.meta.url), 'utf8')
  assert.match(client, /const DEFAULT_URL = 'https:\/\/console\.skillmasterai\.com\/'/)
})
