// Tiny Chrome DevTools Protocol helper for the S1 browser checks.
// Uses headless Chrome (if available) with an isolated profile and ignores the
// local self-signed certificate. No external browser automation package.

import { spawn } from 'node:child_process'
import { mkdirSync, writeFileSync } from 'node:fs'
import { setTimeout as delay } from 'node:timers/promises'
import WebSocket from 'ws'

const CHROME = process.env.CHROME_BIN
  ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'

export async function launchChrome({ debugPort, userDataDir, logFile, windowSize = '1440,900' }) {
  mkdirSync(userDataDir, { recursive: true })
  const out = logFile
    ? (await import('node:fs')).openSync(logFile, 'w')
    : 'ignore'
  const child = spawn(CHROME, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--ignore-certificate-errors',
    `--user-data-dir=${userDataDir}`,
    `--remote-debugging-port=${debugPort}`,
    `--window-size=${windowSize}`,
    'about:blank',
  ], { stdio: ['ignore', out, out] })
  const deadline = Date.now() + 15000
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`http://127.0.0.1:${debugPort}/json/version`)
      if (response.ok) break
    } catch { /* not up yet */ }
    await delay(200)
  }
  const listResponse = await fetch(`http://127.0.0.1:${debugPort}/json/list`)
  const pages = await listResponse.json()
  const page = pages.find(item => item.type === 'page')
  if (!page) throw new Error('Chrome page target not found')
  const client = new CdpClient(page.webSocketDebuggerUrl)
  await client.connect()
  return { child, client }
}

export class CdpClient {
  constructor(wsUrl) {
    this.wsUrl = wsUrl
    this.nextId = 0
    this.pending = new Map()
    this.console = []
    this.logs = []
  }

  async connect() {
    this.ws = new WebSocket(this.wsUrl, { maxPayload: 64 * 1024 * 1024 })
    await new Promise((resolve, reject) => {
      this.ws.once('open', resolve)
      this.ws.once('error', reject)
    })
    this.ws.on('message', data => {
      const message = JSON.parse(data.toString())
      if (message.id && this.pending.has(message.id)) {
        const pending = this.pending.get(message.id)
        this.pending.delete(message.id)
        if (message.error) pending.reject(new Error(message.error.message))
        else pending.resolve(message.result)
        return
      }
      if (message.method === 'Runtime.consoleAPICalled') {
        this.console.push({
          type: message.params.type,
          args: message.params.args.map(arg => arg.value ?? arg.description ?? arg.type),
        })
      }
      if (message.method === 'Log.entryAdded') this.logs.push(message.params.entry)
    })
    await this.send('Page.enable')
    await this.send('Runtime.enable')
    await this.send('Log.enable')
  }

  send(method, params = {}) {
    return new Promise((resolve, reject) => {
      const id = ++this.nextId
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ id, method, params }))
    })
  }

  async evaluate(expression) {
    const result = await this.send('Runtime.evaluate', {
      expression, returnByValue: true, awaitPromise: true,
    })
    if (result.exceptionDetails) {
      throw new Error(`evaluate failed: ${result.exceptionDetails.text ?? JSON.stringify(result.exceptionDetails)}`)
    }
    return result.result.value
  }

  async navigate(url, waitMs = 3500) {
    await this.send('Page.navigate', { url })
    await delay(waitMs)
  }

  async screenshot(filePath) {
    const shot = await this.send('Page.captureScreenshot', { format: 'png' })
    writeFileSync(filePath, Buffer.from(shot.data, 'base64'))
  }

  async setCookie({ url, name, value, httpOnly = true, secure = true, sameSite = 'Lax' }) {
    await this.send('Network.enable')
    const result = await this.send('Network.setCookie', {
      url, name, value, path: '/', httpOnly, secure, sameSite,
    })
    if (result?.success === false) throw new Error(`setCookie failed for ${name}`)
    return result
  }

  async mouseClick(x, y) {
    for (const type of ['mouseMoved', 'mousePressed', 'mouseReleased']) {
      await this.send('Input.dispatchMouseEvent', {
        type, x, y, button: 'left', clickCount: 1,
      })
    }
  }

  async clickVisibleText(text) {
    const target = await this.evaluate(`(() => {
      const target = ${JSON.stringify(text)}
      const visible = [...document.querySelectorAll('*')].filter(el => {
        const r = el.getBoundingClientRect()
        return r.width > 0 && r.height > 0 && (el.textContent ?? '').trim() === target
      }).sort((a, b) => a.children.length - b.children.length
        || a.getBoundingClientRect().width * a.getBoundingClientRect().height
          - b.getBoundingClientRect().width * b.getBoundingClientRect().height)
      const el = visible[0]
      if (!el) return null
      const r = el.getBoundingClientRect()
      return { x: r.x + r.width / 2, y: r.y + r.height / 2, tag: el.tagName }
    })()`)
    if (!target) return { clicked: false }
    await this.mouseClick(target.x, target.y)
    return { clicked: true, ...target }
  }

  async clickSidebarMarker(markerSource) {
    const target = await this.evaluate(`(() => {
      const re = new RegExp(${JSON.stringify(markerSource)}, 'i')
      const visible = [...document.querySelectorAll('*')].filter(el => {
        const r = el.getBoundingClientRect()
        return r.width > 0 && r.height > 0 && r.left >= 0 && r.right <= 340
          && re.test(el.textContent ?? '')
      }).sort((a, b) => (a.textContent ?? '').trim().length - (b.textContent ?? '').trim().length
        || a.getBoundingClientRect().width * a.getBoundingClientRect().height
          - b.getBoundingClientRect().width * b.getBoundingClientRect().height)
      const el = visible[0]
      if (!el) return null
      const r = el.getBoundingClientRect()
      return {
        x: r.x + r.width / 2, y: r.y + r.height / 2, tag: el.tagName,
        text: (el.textContent ?? '').trim().slice(0, 120),
      }
    })()`)
    if (!target) return { clicked: false }
    await this.mouseClick(target.x, target.y)
    return { clicked: true, ...target }
  }

  async clickSelectorCenter(selector) {
    const target = await this.evaluate(`(() => {
      const el = [...document.querySelectorAll(${JSON.stringify(selector)})]
        .find(item => {
          const r = item.getBoundingClientRect()
          return r.width > 0 && r.height > 0
        })
      if (!el) return null
      const r = el.getBoundingClientRect()
      return {
        x: r.x + r.width / 2, y: r.y + r.height / 2,
        tag: el.tagName, expanded: el.getAttribute('aria-expanded'),
        rowKey: el.getAttribute('data-row-key'),
      }
    })()`)
    if (!target) return { clicked: false }
    await this.mouseClick(target.x, target.y)
    return { clicked: true, ...target }
  }

  async clickText(text) {
    return this.evaluate(`(() => {
      const exact = [...document.querySelectorAll('button, [role="button"], a')]
        .find(el => el.innerText && el.innerText.trim() === ${JSON.stringify(text)})
      if (exact) { exact.click(); return { clicked: true, kind: 'button', tag: exact.tagName } }
      const leaf = [...document.querySelectorAll('*')].find(el =>
        el.children.length === 0 && el.textContent && el.textContent.trim() === ${JSON.stringify(text)})
      if (leaf) { leaf.click(); return { clicked: true, kind: 'leaf', tag: leaf.tagName } }
      return { clicked: false }
    })()`)
  }

  async typeAndSend(text) {
    const focused = await this.evaluate(`(() => {
      const editor = document.querySelector('[role="textbox"][contenteditable="true"]')
        ?? document.querySelector('textarea')
      if (!editor) return false
      editor.focus()
      return true
    })()`)
    if (!focused) throw new Error('no composer textbox found')
    await this.send('Input.insertText', { text })
    await delay(150)
    // Send one Enter key sequence (keyDown/keyUp). The contenteditable composer
    // accepts Enter directly; no extra char event is needed.
    await this.send('Input.dispatchKeyEvent', {
      type: 'keyDown', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13,
    })
    await this.send('Input.dispatchKeyEvent', {
      type: 'keyUp', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13,
    })
  }

  close() {
    try { this.ws.close() } catch { /* ignore */ }
  }
}
