import { writeFile } from 'node:fs/promises'

const output = process.argv[2]
if (output === undefined) {
  console.error('usage: node screenshot.mjs <output.png>')
  process.exit(2)
}
const endpoint = process.env.CDP_ENDPOINT ?? 'http://127.0.0.1:9222'
const targets = await (await fetch(`${endpoint}/json`)).json()
const target = targets.find(item => item.type === 'page' && item.url.startsWith('dsh-app://app/'))
if (target === undefined) throw new Error('no dsh-app page target')
const socket = new WebSocket(target.webSocketDebuggerUrl)
await new Promise((resolve, reject) => {
  socket.addEventListener('open', resolve, { once: true })
  socket.addEventListener('error', reject, { once: true })
})
let nextId = 1
const pending = new Map()
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data)
  const waiter = pending.get(message.id)
  if (waiter === undefined) return
  pending.delete(message.id)
  if (message.error !== undefined) waiter.reject(new Error(JSON.stringify(message.error)))
  else waiter.resolve(message.result)
})
const send = (method, params = {}) => new Promise((resolve, reject) => {
  const id = nextId++
  pending.set(id, { resolve, reject })
  socket.send(JSON.stringify({ id, method, params }))
})
const result = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
socket.close()
await writeFile(output, Buffer.from(result.data, 'base64'))
console.log(output)
