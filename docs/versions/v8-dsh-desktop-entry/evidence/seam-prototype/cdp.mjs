const endpoint = process.env.CDP_ENDPOINT ?? 'http://127.0.0.1:9222'
const expression = process.argv[2]
if (expression === undefined) {
  console.error('usage: node cdp.mjs <javascript-expression>')
  process.exit(2)
}
const targets = await (await fetch(`${endpoint}/json`)).json()
const target = targets.find(item => item.type === 'page' && item.url.startsWith('dsh-app://app/'))
if (target === undefined) {
  console.error('no dsh-app page target')
  console.error(JSON.stringify(targets.map(item => ({ type: item.type, url: item.url })), undefined, 2))
  process.exit(1)
}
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
const result = await send('Runtime.evaluate', {
  expression,
  awaitPromise: true,
  returnByValue: true,
  userGesture: true,
})
socket.close()
if (result.exceptionDetails !== undefined) {
  console.error(JSON.stringify(result.exceptionDetails, undefined, 2))
  process.exit(1)
}
console.log(JSON.stringify(result.result, undefined, 2))
