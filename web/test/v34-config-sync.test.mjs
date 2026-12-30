import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

const NEW_TOOLS = [
  'session_detail', 'session_dispatch', 'attention_answer',
  'attention_decide', 'subagent_stop',
]

function read(path) {
  return readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8')
}

test('v34 new tools are present in the portal default allowlist', () => {
  const yml = read('services/portal/src/main/resources/application.yml')
  const line = yml.split('\n').find(entry => entry.includes('tool-guard-allow:'))
  assert.ok(line, 'tool-guard-allow missing')
  for (const tool of NEW_TOOLS) {
    assert.ok(line.split(',').includes(tool), `${tool} missing from application.yml allowlist`)
  }
})

test('v34 new tools are present in both deploy workflow allowlist loops', () => {
  for (const path of [
    '.github/workflows/staging-deploy.yml',
    '.github/workflows/online-deploy.yml',
  ]) {
    const workflow = read(path)
    const line = workflow.split('\n').find(entry => entry.includes('for tool in '))
    assert.ok(line, `${path} tool loop missing`)
    const loop = line.slice(line.indexOf('for tool in ') + 'for tool in '.length)
    const words = new Set(loop.split(/[;\s]+/))
    for (const tool of NEW_TOOLS) {
      assert.ok(words.has(tool), `${tool} missing from ${path}`)
    }
  }
})

test('node_list is present in the default allowlist and both deploy loops', () => {
  const yml = read('services/portal/src/main/resources/application.yml')
  const line = yml.split('\n').find(entry => entry.includes('tool-guard-allow:'))
  assert.ok(line, 'tool-guard-allow missing')
  const allow = line.slice(line.indexOf('tool-guard-allow:') + 'tool-guard-allow:'.length)
    .trim().split(':').pop().split(',')
  assert.ok(allow.includes('node_list'), 'node_list missing from application.yml allowlist')
  for (const path of [
    '.github/workflows/staging-deploy.yml',
    '.github/workflows/online-deploy.yml',
  ]) {
    const workflow = read(path)
    const loopLine = workflow.split('\n').find(entry => entry.includes('for tool in '))
    assert.ok(loopLine, `${path} tool loop missing`)
    const words = new Set(loopLine.slice(loopLine.indexOf('for tool in ') + 'for tool in '.length).split(/[;\s]+/))
    assert.ok(words.has('node_list'), `node_list missing from ${path} allowlist loop`)
  }
})
