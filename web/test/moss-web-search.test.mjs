import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  apply,
  mapVolcengineResponse,
  searchVolcengine,
} from '../src/moss-web-search.mjs'

const okPayload = {
  Result: {
    WebResults: [
      {
        Url: 'https://a.example/page',
        Title: 'A',
        Snippet: 'short',
        Summary: 'longer',
        PublishTime: '2026-01-02T00:00:00+08:00',
      },
      { Url: 'https://a.example/page', Title: 'duplicate' },
      { Url: 'https://b.example/page', Title: 'B' },
    ],
  },
}

function fakeFetch(payload, { status = 200, capture } = {}) {
  return async (url, options) => {
    if (capture) capture.push({ url, options })
    return {
      ok: status >= 200 && status < 300,
      status,
      json: async () => payload,
    }
  }
}

test('maps WebResults and dedupes by URL', () => {
  const result = mapVolcengineResponse(okPayload)
  assert.equal(result.sources.length, 2)
  assert.equal(result.truncated, false)
  assert.deepEqual(result.sources[0], {
    url: 'https://a.example/page',
    title: 'A',
    snippet: 'short',
    summary: 'longer',
    publishedAt: '2026-01-02T00:00:00+08:00',
  })
  assert.deepEqual(result.sources[1], { url: 'https://b.example/page', title: 'B' })
})

test('caps Count at 10 and honors a smaller maxResults', async () => {
  const calls = []
  const fetchImpl = fakeFetch(okPayload, { capture: calls })
  await searchVolcengine({ query: 'q', maxResults: 50 }, { key: 'k', fetchImpl })
  assert.equal(JSON.parse(calls[0].options.body).Count, 10)
  assert.equal(calls[0].options.headers.Authorization, 'Bearer k')
  assert.equal(calls[0].options.headers['X-Traffic-Tag'], 'skill_web_search_common')

  calls.length = 0
  await searchVolcengine({ query: 'q', maxResults: 3 }, { key: 'k', fetchImpl })
  assert.equal(JSON.parse(calls[0].options.body).Count, 3)
})

test('missing key is a credential error', async () => {
  await assert.rejects(
    () => searchVolcengine({ query: 'q' }, { key: '' }),
    error => error.code === 'WEB_PROVIDER_CREDENTIAL_MISSING')
})

test('API-level auth error maps to credential error', async () => {
  const payload = {
    ResponseMetadata: { Error: { Code: 'invalid_api_key', CodeN: 700901, Message: 'invalid api key' } },
    Result: null,
  }
  await assert.rejects(
    () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: fakeFetch(payload) }),
    error => error.code === 'WEB_PROVIDER_CREDENTIAL_MISSING'
      && /鉴权失败/.test(error.message))
})

test('quota and rate-limit codes map to their own errors', async () => {
  for (const [code, expected] of [
    ['10406', 'WEB_PROVIDER_QUOTA_EXHAUSTED'],
    ['10407', 'WEB_PROVIDER_QUOTA_EXHAUSTED'],
    ['700429', 'WEB_PROVIDER_RATE_LIMITED'],
  ]) {
    const payload = { ResponseMetadata: { Error: { Code: code, Message: 'x' } }, Result: null }
    await assert.rejects(
      () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: fakeFetch(payload) }),
      error => error.code === expected)
  }
})

test('network failure and non-JSON responses are provider errors', async () => {
  const failing = async () => { throw new Error('boom') }
  await assert.rejects(
    () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: failing }),
    error => error.code === 'WEB_PROVIDER_ERROR' && /请求失败/.test(error.message))

  const badJson = async () => ({ ok: true, status: 200, json: async () => { throw new Error('bad') } })
  await assert.rejects(
    () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: badJson }),
    error => error.code === 'WEB_PROVIDER_ERROR' && /非 JSON/.test(error.message))
})

test('registers the moss provider and reports availability from the environment', async () => {
  const previous = process.env.WEB_SEARCH_KEY
  process.env.WEB_SEARCH_KEY = 'test-key'
  try {
    let registered
    const ctx = {
      logger: { info() {}, warn() {} },
      web: {
        registerSearchProvider(provider) {
          registered = provider
        },
      },
    }
    apply(ctx)
    assert.equal(registered?.id, 'moss')
    assert.equal(registered.title, 'Volcengine')
    assert.equal(registered.available(), true)
    assert.equal(await registered.ready(), true)
    assert.equal(typeof registered.search, 'function')
  } finally {
    if (previous === undefined) delete process.env.WEB_SEARCH_KEY
    else process.env.WEB_SEARCH_KEY = previous
  }
})

test('does not register twice when the provider already exists', () => {
  let calls = 0
  apply({
    logger: { info() {}, warn() {} },
    web: {
      listProviders: () => ({ search: [{ id: 'moss' }], fetch: [] }),
      registerSearchProvider() { calls += 1 },
    },
  })
  assert.equal(calls, 0)

  assert.doesNotThrow(() => apply({
    logger: { info() {}, warn() {} },
    web: {
      registerSearchProvider() {
        throw new Error('a web provider with id "moss" is already registered')
      },
    },
  }))
})

test('an empty Result without WebResults is zero results, not an error', () => {
  assert.deepEqual(mapVolcengineResponse({ Result: {} }), { sources: [], truncated: false })
  assert.deepEqual(mapVolcengineResponse({ Result: { WebResults: null } }),
    { sources: [], truncated: false })
})

test('symbolic Code falls back to a numeric CodeN', async () => {
  for (const Code of ['rate_limited', '']) {
    const payload = {
      ResponseMetadata: { Error: { Code, CodeN: 10406, Message: 'quota' } },
      Result: null,
    }
    await assert.rejects(
      () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: fakeFetch(payload) }),
      error => error.code === 'WEB_PROVIDER_QUOTA_EXHAUSTED'
        && error.message.startsWith('[WEB_PROVIDER_QUOTA_EXHAUSTED]'))
  }
})

test('HTTP 401/403 maps to the credential error even without an API error body', async () => {
  for (const status of [401, 403]) {
    const plain = fakeFetch({ error: 'nope' }, { status })
    await assert.rejects(
      () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: plain }),
      error => error.code === 'WEB_PROVIDER_CREDENTIAL_MISSING')
    const nonJson = async () => ({
      ok: false,
      status,
      json: async () => { throw new Error('html') },
    })
    await assert.rejects(
      () => searchVolcengine({ query: 'q' }, { key: 'k', fetchImpl: nonJson }),
      error => error.code === 'WEB_PROVIDER_CREDENTIAL_MISSING')
  }
})

test('a caller cancellation is rethrown unchanged', async () => {
  const controller = new AbortController()
  controller.abort(new Error('cancelled by caller'))
  const failing = async () => { throw new Error('cancelled by caller') }
  await assert.rejects(
    () => searchVolcengine({ query: 'q' }, { key: 'k', signal: controller.signal, fetchImpl: failing }),
    error => error.message === 'cancelled by caller' && error.code === undefined)
})

test('provider reports unavailable without a key', () => {
  const previous = process.env.WEB_SEARCH_KEY
  delete process.env.WEB_SEARCH_KEY
  try {
    let registered
    apply({
      logger: { info() {}, warn() {} },
      web: { registerSearchProvider(provider) { registered = provider } },
    })
    assert.equal(registered.available(), false)
  } finally {
    if (previous !== undefined) process.env.WEB_SEARCH_KEY = previous
  }
})
