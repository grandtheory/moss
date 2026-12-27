import assert from 'node:assert/strict'
import http from 'node:http'
import zlib from 'node:zlib'
import { test } from 'node:test'

import { createTunnelProxy } from '../src/tunnel-proxy.mjs'

function startServer(handler) {
  return new Promise(resolve => {
    const server = http.createServer(handler)
    server.listen(0, '127.0.0.1', () => {
      resolve({ server, port: server.address().port })
    })
  })
}

function collect(proxy, frame, doneType = 'proxy.http.response.end') {
  return new Promise(resolve => {
    const frames = []
    const originalSend = frame.__send
    proxy.handle(frame)
    resolve({ frames, send: originalSend })
  })
}

function harness(port) {
  const frames = []
  let waiter = null
  const proxy = createTunnelProxy({
    getDshTarget: () => ({ port, baseUrl: `http://127.0.0.1:${port}`, cookieHeader: 'sid=test' }),
    send: frame => {
      frames.push(frame)
      if (waiter && waiter.match(frame)) {
        const resolve = waiter.resolve
        waiter = null
        resolve(frames.splice(0))
      }
    },
  })
  function request(frame, match = f => f.type === 'proxy.http.response.end' || f.type === 'proxy.http.error') {
    const existing = frames.splice(0)
    return new Promise(resolve => {
      waiter = { match, resolve }
      for (const f of existing) {
        if (match(f)) {
          waiter = null
          resolve([f])
          return
        }
      }
      proxy.handle(frame)
    }).then(batch => existing.length > 0 ? [...existing, ...batch] : batch)
  }
  return { proxy, request }
}

test('tunnel proxy compresses static assets, adds ETag and answers 304', async () => {
  const body = Buffer.from('console.log("moss static asset");\n'.repeat(120))
  const { server, port } = await startServer((req, res) => {
    if (req.headers['if-none-match']) {
      res.writeHead(304, { ETag: req.headers['if-none-match'] })
      res.end()
      return
    }
    res.writeHead(200, {
      'Content-Type': 'text/javascript; charset=utf-8',
      'Content-Length': body.length,
    })
    res.end(body)
  })
  try {
    const { request } = harness(port)
    const first = await request({
      type: 'proxy.http.request', reqId: 'r_static', method: 'GET', path: '/app.js',
      headers: { 'Accept-Encoding': 'gzip' },
    })
    const start = first.find(f => f.type === 'proxy.http.response.start')
    assert.equal(start.status, 200)
    const encodingKey = Object.keys(start.headers).find(k => k.toLowerCase() === 'content-encoding')
    assert.equal(start.headers[encodingKey], 'gzip')
    const etagKey = Object.keys(start.headers).find(k => k.toLowerCase() === 'etag')
    assert.match(start.headers[etagKey], /^".+"$/)
    const varyKey = Object.keys(start.headers).find(k => k.toLowerCase() === 'vary')
    assert.match(start.headers[varyKey], /Accept-Encoding/i)
    const compressed = Buffer.concat(first
      .filter(f => f.type === 'proxy.http.response.chunk')
      .map(f => Buffer.from(f.dataBase64, 'base64')))
    assert.deepEqual(zlib.gunzipSync(compressed), body)
    const second = await request({
      type: 'proxy.http.request', reqId: 'r_304', method: 'GET', path: '/app.js',
      headers: { 'Accept-Encoding': 'gzip', 'If-None-Match': start.headers[etagKey] },
    })
    const start304 = second.find(f => f.type === 'proxy.http.response.start')
    assert.equal(start304.status, 304)
    assert.equal(second.some(f => f.type === 'proxy.http.response.chunk'), false)
  } finally {
    await new Promise(resolve => server.close(resolve))
  }
})

test('tunnel proxy splits large HTTP responses below the gateway frame budget', async () => {
  const body = Buffer.alloc(900 * 1024, 7)
  const { server, port } = await startServer((req, res) => {
    res.writeHead(200, {
      'Content-Type': 'application/octet-stream',
      'Content-Length': body.length,
    })
    res.end(body)
  })
  try {
    const { request } = harness(port)
    const frames = await request({
      type: 'proxy.http.request', reqId: 'r_big', method: 'GET', path: '/big',
      headers: {},
    })
    const chunks = frames.filter(f => f.type === 'proxy.http.response.chunk')
    assert.ok(chunks.length >= 3)
    for (const chunk of chunks) {
      assert.ok(Buffer.from(chunk.dataBase64, 'base64').length <= 384 * 1024)
    }
    const total = Buffer.concat(chunks.map(f => Buffer.from(f.dataBase64, 'base64')))
    assert.equal(total.length, body.length)
    assert.equal(total[0], 7)
  } finally {
    await new Promise(resolve => server.close(resolve))
  }
})

test('tunnel proxy reassembles chunked request bodies and rewrites Location case-insensitively', async () => {
  const { server, port } = await startServer((req, res) => {
    if (req.url === '/redirect') {
      res.writeHead(302, { location: `http://127.0.0.1:${port}/after` })
      res.end()
      return
    }
    const chunks = []
    req.on('data', chunk => chunks.push(chunk))
    req.on('end', () => {
      const body = Buffer.concat(chunks)
      res.writeHead(200, { 'Content-Type': 'text/plain' })
      res.end(`${req.method}:${body.length}:${body.toString('utf8').slice(0, 8)}`)
    })
  })
  try {
    const { request, proxy } = harness(port)
    const part1 = Buffer.alloc(300 * 1024, 65)
    const part2 = Buffer.from('tail')
    const outgoing = request({
      type: 'proxy.http.request', reqId: 'r_body', method: 'POST', path: '/echo',
      headers: {}, bodyChunks: 2,
    })
    proxy.handle({
      type: 'proxy.http.request.chunk', reqId: 'r_body', seq: 0, final: false,
      dataBase64: part1.toString('base64'),
    })
    proxy.handle({
      type: 'proxy.http.request.chunk', reqId: 'r_body', seq: 1, final: true,
      dataBase64: part2.toString('base64'),
    })
    const frames = await outgoing
    const echoed = Buffer.concat(frames
      .filter(f => f.type === 'proxy.http.response.chunk')
      .map(f => Buffer.from(f.dataBase64, 'base64'))).toString('utf8')
    assert.equal(echoed, `POST:${part1.length + part2.length}:AAAAAAAA`)

    const redirect = await request({
      type: 'proxy.http.request', reqId: 'r_redirect', method: 'GET', path: '/redirect',
      headers: {},
    })
    const start = redirect.find(f => f.type === 'proxy.http.response.start')
    const locationKey = Object.keys(start.headers).find(k => k.toLowerCase() === 'location')
    assert.equal(start.headers[locationKey], '/after')
  } finally {
    await new Promise(resolve => server.close(resolve))
  }
})
