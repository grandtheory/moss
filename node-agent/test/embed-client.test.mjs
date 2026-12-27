import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(
  new URL('../plugins/moss-node-embed-client/client.js', import.meta.url), 'utf8')

function loadPlugin() {
  let definition = null
  const windowMock = {
    __ModuleLoader__: { load(value) { definition = value } },
    location: { href: 'https://node-test.example/?moss_embed=1&moss_session=s_1' },
    ancestorOrigins: [],
    addEventListener() {},
    removeEventListener() {},
    parent: null,
  }
  const style = { textContent: '', remove() {} }
  const documentMock = {
    documentElement: { setAttribute() {}, removeAttribute() {} },
    head: { appendChild() {} },
    createElement() { return style },
  }
  new Function('window', 'document', source)(windowMock, documentMock)
  const module = definition.factory(() => ({
    useState() {}, useEffect() {}, useCallback(fn) { return fn }, createElement() {},
  }))
  const ctx = {
    effect(fn) { const cleanup = fn(); if (typeof cleanup === 'function') cleanup() },
    get() { return undefined },
  }
  module.apply(ctx)
  return style.textContent
}

test('embed mode hides DSH sidebar and reserves the grid for the file pane', () => {
  const css = loadPlugin()
  assert.match(css, /html\[data-moss-embed="1"\] \[class\*="_sidebarCol"\]/)
  assert.match(css, /html\[data-moss-embed="1"\] div:has\(> \[data-shell-bottom\]\) > div:has\(\[data-sidebar-toggle\]\)/)
  assert.match(css, /grid-template-columns: 0 minmax\(0, 1fr\) minmax\(0, 45%\) !important/)
  assert.match(css, /\[data-rightbar-collapsed\] \{ grid-template-columns: 0 minmax\(0, 1fr\) 0 !important/)
})
