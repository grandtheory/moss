import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { mock, test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const source = readFileSync(
  join(here, '../src/moss-notifications-client/client.js'), 'utf8')

function memoryStorage(seed = {}) {
  const values = new Map(Object.entries(seed))
  return {
    getItem(key) {
      return values.has(key) ? values.get(key) : null
    },
    setItem(key, value) {
      values.set(key, String(value))
    },
    removeItem(key) {
      values.delete(key)
    },
  }
}

function loadClient(overrides = {}, reactOverrides = {}) {
  let definition
  const window = {
    matchMedia: () => ({ matches: true }),
    localStorage: memoryStorage(),
    __ModuleLoader__: {
      load(candidate) {
        definition = candidate
      },
    },
    ...overrides,
  }
  new Function('window', source)(window)
  assert.ok(definition, 'client bundle did not register a module')
  assert.equal(definition.id, '@moss/notifications-client')

  const react = {
    createElement: (type, props, ...children) => ({ type, props, children }),
    useState: value => [value, () => {}],
    useEffect: () => {},
    useRef: value => ({ current: value }),
    ...reactOverrides,
  }
  const module = definition.factory(name => {
    if (name !== 'react') throw new Error(`unexpected require: ${name}`)
    return react
  })
  return { module, meta: definition.meta, window }
}

function hookRuntime() {
  const states = []
  const refs = []
  const effects = []
  let stateCursor = 0
  let refCursor = 0
  let effectCursor = 0
  let pending = []
  const hooks = {
    reset() {
      stateCursor = 0
      refCursor = 0
      effectCursor = 0
      pending = []
    },
    useState(initial) {
      const index = stateCursor++
      if (!(index in states)) states[index] = typeof initial === 'function' ? initial() : initial
      return [states[index], next => {
        states[index] = typeof next === 'function' ? next(states[index]) : next
      }]
    },
    useRef(initial) {
      const index = refCursor++
      if (!(index in refs)) refs[index] = { current: initial }
      return refs[index]
    },
    useEffect(fn, deps) {
      const index = effectCursor++
      const previous = effects[index]
      const changed = previous === undefined || deps === undefined
        || previous.deps === undefined
        || deps.length !== previous.deps.length
        || deps.some((value, position) => !Object.is(value, previous.deps[position]))
      if (changed) pending.push({ index, fn, deps })
    },
    async render(Component, props) {
      hooks.reset()
      const tree = Component(props)
      const queued = pending
      pending = []
      for (const entry of queued) {
        const previous = effects[entry.index]
        if (previous?.cleanup !== undefined && previous.cleanup !== null) {
          await previous.cleanup()
        }
        const cleanup = entry.fn()
        effects[entry.index] = { deps: entry.deps, cleanup }
      }
      return tree
    },
    async unmount() {
      for (const entry of effects) {
        if (entry?.cleanup) await entry.cleanup()
      }
      effects.length = 0
    },
  }
  return hooks
}

function collectElements(tree, found = []) {
  if (tree === null || typeof tree !== 'object') return found
  if (Array.isArray(tree)) {
    for (const child of tree) collectElements(child, found)
    return found
  }
  if (tree.type !== undefined) found.push(tree)
  for (const child of tree.children ?? []) collectElements(child, found)
  return found
}

function textOf(node) {
  if (node === null || node === undefined || typeof node === 'boolean') return ''
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(textOf).join('')
  return textOf(node.children ?? [])
}

function fullText(tree) {
  return collectElements(tree).map(textOf).join(' ')
}

function jsonResponse(body, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    async json() {
      return body
    },
  })
}

const CONNECTED_STATE = {
  supported: true,
  localDevice: {
    deviceId: 'dev_local',
    name: 'OPPO Find X8',
    status: 'CONNECTED',
    lastSeenAt: '2026-12-16T10:00:00Z',
    lastDisconnectedAt: null,
    createdAt: '2026-12-16T09:00:00Z',
  },
  devices: [
    {
      deviceId: 'dev_local',
      name: 'OPPO Find X8',
      status: 'CONNECTED',
      lastSeenAt: '2026-12-16T10:00:00Z',
      lastDisconnectedAt: null,
      createdAt: '2026-12-16T09:00:00Z',
    },
    {
      deviceId: 'dev_other',
      name: '小米手机',
      status: 'OFFLINE',
      lastSeenAt: '2026-12-16T08:00:00Z',
      lastDisconnectedAt: '2026-12-16T08:00:00Z',
      createdAt: '2026-12-16T07:00:00Z',
    },
  ],
  actions: {
    requestPermission: 'intent://notifications/permission#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
    openSystemSettings: 'intent://notifications/settings#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
    resumeService: 'intent://notifications/resume#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
  },
}

async function settle() {
  await new Promise(resolve => setTimeout(resolve, 10))
}

async function renderUntil(hooks, Component, predicate, attempts = 8) {
  let tree
  for (let i = 0; i < attempts; i++) {
    tree = await hooks.render(Component, {})
    if (predicate(tree)) return tree
    await settle()
  }
  return tree
}

test('registers the notification settings section and exact copy', () => {
  const { module, meta } = loadClient()
  const registrations = []
  const ctx = {
    slots: {
      inject(_name, register) {
        return register()
      },
      register(options, component) {
        registrations.push({ options, component })
        return () => {}
      },
    },
    effect(factory) {
      const dispose = factory()
      return typeof dispose === 'function' ? dispose : () => {}
    },
  }
  module.apply(ctx)
  assert.deepEqual(module.inject, ['slots'])
  const section = registrations.find(entry =>
    entry.options.name === 'settings.section' && entry.options.id === 'moss-notifications')
  assert.ok(section, 'notifications settings section was not registered')
  assert.equal(section.options.order, 25)
  assert.equal(section.options.label(), '通知')
  const css = meta().stylesheets['moss-notifications.css'].text()
  assert.ok(css.includes('.mn-prefs'))
  assert.ok(css.includes('prefers-reduced-motion'))
  for (const copy of [
    '主会话或项目会话完成时，在 Moss Android App 中提醒你。',
    '开启后，锁屏或切到后台时，主会话或项目会话完成会提醒你。',
    '正在请求通知权限并绑定本机。如系统弹出提示，请选择“允许”或“打开”。',
    '后台通知服务运行中。锁屏或切到后台时，主会话或项目会话完成会提醒你。',
    '通知权限未授权，无法弹出完成通知。请在系统设置中允许 Moss 通知后重试。',
    '后台连接已断开，正在自动重连；期间完成的会话会在恢复后补发通知。',
    '后台通知服务没有运行。请重新开启通知服务；如果仍无法恢复，请检查电池设置。',
    '完成通知需要在最新版 Moss Android App 中开启。',
    '通知只发送给当前登录账号绑定的设备；退出登录或切换账号后，本机需要重新开启。',
    '收不到通知？查看省电设置',
    '解绑这台设备？',
    '正在读取设备…',
    '无法读取设备，请重试。',
    '关闭中…',
  ]) {
    assert.ok(source.includes(copy), `missing copy: ${copy}`)
  }
})

test('connected state renders local status, account note, power tips and device list', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({}, hooks)
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    requests.push([url, options])
    if (url === '/portal/notifications/api/state') return jsonResponse(CONNECTED_STATE)
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    return jsonResponse({}, 200)
  }
  const view = await hooks.render(module.NotificationsSection, {})
  await settle()
  const tree = await hooks.render(module.NotificationsSection, {})
  const text = fullText(tree)
  assert.ok(text.includes('通知'))
  assert.ok(text.includes('本机通知'))
  assert.ok(text.includes('已开启'))
  assert.ok(text.includes('发送测试通知'))
  assert.ok(text.includes('关闭本机通知'))
  assert.ok(text.includes('OPPO Find X8'))
  assert.ok(text.includes('本机'))
  assert.ok(text.includes('已连接'))
  assert.ok(text.includes('小米手机'))
  assert.ok(text.includes('上次连接'))

  const powerToggle = collectElements(tree).find(node =>
    node.type === 'button' && textOf(node).includes('收不到通知？查看省电设置'))
  assert.ok(powerToggle)
  powerToggle.props.onClick()
  const opened = await hooks.render(module.NotificationsSection, {})
  const openedText = fullText(opened)
  assert.ok(openedText.includes('小米：设置 → 应用设置 → 应用管理 → Moss'))
  assert.ok(openedText.includes('OPPO：设置 → 电池 → 应用耗电管理 → Moss'))
  assert.ok(openedText.includes('vivo / iQOO：设置 → 电池 → 后台耗电管理 → Moss → 允许后台耗电'))
  assert.ok(openedText.includes('开启熄屏通知、锁屏通知、悬浮通知'))
  assert.ok(openedText.includes('华为：设置 → 应用 → 应用启动管理 → Moss'))

  const testButton = collectElements(opened).find(node =>
    node.type === 'button' && textOf(node) === '发送测试通知')
  assert.ok(testButton)
  testButton.props.onClick()
  await settle()
  const afterTest = await hooks.render(module.NotificationsSection, {})
  assert.ok(fullText(afterTest).includes('测试通知已发送，请查看通知栏。'))
  assert.ok(requests.some(([url, options]) =>
    url === '/portal/notifications/api/devices/dev_local/test'
    && options.method === 'POST'))
  await hooks.unmount()
})

test('unsupported state explains the latest Android App requirement and keeps devices readable', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({}, hooks)
  globalThis.fetch = async url => {
    if (url === '/portal/notifications/api/state') {
      return jsonResponse({
        supported: false,
        localDevice: null,
        actions: {},
      })
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    return jsonResponse({}, 200)
  }
  await hooks.render(module.NotificationsSection, {})
  await settle()
  const tree = await hooks.render(module.NotificationsSection, {})
  const text = fullText(tree)
  assert.ok(text.includes('不支持'))
  assert.ok(text.includes('完成通知需要在最新版 Moss Android App 中开启。'))
  assert.ok(text.includes('OPPO Find X8'))
  const buttons = collectElements(tree).filter(node =>
    node.type === 'button' || node.type === 'a')
  assert.equal(buttons.some(node => textOf(node).includes('开启本机通知')), false)
  await hooks.unmount()
})

test('ordinary browser outside standalone mode is unsupported even when server allows Android', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({ matchMedia: () => ({ matches: false }) }, hooks)
  globalThis.fetch = async url => {
    if (url === '/portal/notifications/api/state') {
      return jsonResponse({ ...CONNECTED_STATE, localDevice: null, devices: [] })
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: [] })
    }
    return jsonResponse({}, 200)
  }
  await hooks.render(module.NotificationsSection, {})
  await settle()
  const tree = await hooks.render(module.NotificationsSection, {})
  const text = fullText(tree)
  assert.ok(text.includes('不支持'))
  const buttons = collectElements(tree).filter(node =>
    node.type === 'button' || node.type === 'a')
  assert.equal(buttons.some(node => textOf(node).includes('开启本机通知')), false)
  await hooks.unmount()
})

test('enable flow polls pairing, refreshes state and lands on enabled', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({}, hooks)
  let stateCalls = 0
  let pollCalls = 0
  globalThis.fetch = async (url, options = {}) => {
    if (url === '/portal/notifications/api/state') {
      stateCalls += 1
      if (stateCalls === 1) {
        return jsonResponse({
          ...CONNECTED_STATE,
          localDevice: null,
          devices: [],
        })
      }
      return jsonResponse(CONNECTED_STATE)
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: stateCalls > 1 ? CONNECTED_STATE.devices : [] })
    }
    if (url === '/portal/notifications/api/pairings' && options.method === 'POST') {
      return jsonResponse({
        pairingId: 'pr_1',
        code: 'code-1',
        expiresAt: '2026-12-16T10:05:00Z',
        intentUri: 'intent://notifications/pair?code=code-1#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
      })
    }
    if (url === '/portal/notifications/api/pairings/pr_1') {
      pollCalls += 1
      return jsonResponse({
        pairingId: 'pr_1',
        status: 'PAIRED',
        deviceId: 'dev_local',
        device: CONNECTED_STATE.localDevice,
      })
    }
    return jsonResponse({}, 200)
  }
  const waiting = await renderUntil(hooks, module.NotificationsSection, tree =>
    collectElements(tree).some(node =>
      node.type === 'a' && textOf(node) === '开启本机通知'))
  assert.ok(fullText(waiting).includes('未开启'))
  const enable = collectElements(waiting).find(node =>
    node.type === 'a' && textOf(node) === '开启本机通知')
  assert.ok(enable, 'enable anchor missing')
  assert.ok(enable.props.href.startsWith('intent://notifications/pair?code=code-1'))
  enable.props.onClick()
  const enabled = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('已开启'))
  assert.ok(fullText(enabled).includes('已开启'))
  assert.ok(pollCalls >= 1)
  await hooks.unmount()
})

test('denied pairing shows permission state and survives reload via the browser pairing claim', async () => {
  const hooks = hookRuntime()
  const { module, window } = loadClient({}, hooks)
  let denied = false
  let pairRequests = 0
  globalThis.fetch = async (url, options = {}) => {
    if (url === '/portal/notifications/api/state') {
      return jsonResponse({
        ...CONNECTED_STATE,
        localDevice: null,
        devices: [],
      })
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: [] })
    }
    if (url === '/portal/notifications/api/pairings' && options.method === 'POST') {
      return jsonResponse({
        pairingId: 'pr_deny',
        code: 'code-deny',
        expiresAt: '2026-12-16T10:05:00Z',
        intentUri: 'intent://notifications/pair?code=code-deny#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
      })
    }
    if (url === '/portal/notifications/api/pairings/pr_deny') {
      pairRequests += 1
      assert.equal(options.headers['X-Moss-Pairing-Code'], 'code-deny')
      return jsonResponse(denied
        ? { pairingId: 'pr_deny', status: 'DENIED', deviceId: null }
        : { pairingId: 'pr_deny', status: 'DENIED', deviceId: null })
    }
    return jsonResponse({}, 200)
  }
  const waiting = await renderUntil(hooks, module.NotificationsSection, tree =>
    collectElements(tree).some(node =>
      node.type === 'a' && textOf(node) === '开启本机通知'))
  const enable = collectElements(waiting).find(node =>
    node.type === 'a' && textOf(node) === '开启本机通知')
  enable.props.onClick()
  const deniedTree = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('权限未授权'))
  denied = true
  const text = fullText(deniedTree)
  assert.ok(text.includes('权限未授权'))
  assert.ok(text.includes('重新授权'))
  assert.ok(text.includes('打开系统设置'))
  const reauthorize = collectElements(deniedTree).find(node =>
    node.type === 'a' && textOf(node) === '重新授权')
  assert.ok(reauthorize)
  const beforeReauth = pairRequests
  reauthorize.props.onClick()
  await settle()
  const afterReauth = await hooks.render(module.NotificationsSection, {})
  assert.equal(pairRequests, beforeReauth)
  assert.ok(fullText(afterReauth).includes('权限未授权'))
  assert.ok(window.localStorage.getItem('moss-notifications-pairing-claim'))
  await hooks.unmount()

  const reloadedHooks = hookRuntime()
  const reloaded = loadClient({ localStorage: window.localStorage }, reloadedHooks)
  await reloadedHooks.render(reloaded.module.NotificationsSection, {})
  await settle()
  const reloadedTree = await reloadedHooks.render(reloaded.module.NotificationsSection, {})
  const reloadedText = fullText(reloadedTree)
  assert.ok(reloadedText.includes('权限未授权'))
  assert.ok(reloadedText.includes('重新授权'))
  await reloadedHooks.unmount()
})

test('browser pairing claim sends its code and claims the local cookie after App pairing', async () => {
  const hooks = hookRuntime()
  const storage = memoryStorage({
    'moss-notifications-pairing-claim': JSON.stringify({
      pairingId: 'pr_claim',
      code: 'code-claim',
      expiresAt: '2026-12-16T10:05:00Z',
      intentUri: 'intent://notifications/pair?code=code-claim#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
    }),
  })
  const { module } = loadClient({ localStorage: storage }, hooks)
  let claimed = false
  let pairStatusCalls = 0
  let claimedHeader = null
  globalThis.fetch = async (url, options = {}) => {
    if (url === '/portal/notifications/api/state') {
      return jsonResponse(claimed ? CONNECTED_STATE : {
        ...CONNECTED_STATE,
        localDevice: null,
        devices: CONNECTED_STATE.devices,
      })
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    if (url === '/portal/notifications/api/pairings/pr_claim') {
      pairStatusCalls += 1
      claimedHeader = options.headers?.['X-Moss-Pairing-Code'] ?? null
      claimed = true
      return jsonResponse({
        pairingId: 'pr_claim',
        status: 'PAIRED',
        deviceId: 'dev_local',
        device: CONNECTED_STATE.localDevice,
        expiresAt: '2026-12-16T10:05:00Z',
      })
    }
    return jsonResponse({}, 200)
  }
  const tree = await renderUntil(hooks, module.NotificationsSection, value =>
    fullText(value).includes('已开启'))
  assert.ok(fullText(tree).includes('已开启'))
  assert.ok(pairStatusCalls >= 1)
  assert.equal(claimedHeader, 'code-claim')
  assert.equal(storage.getItem('moss-notifications-pairing-claim'), null)
  await hooks.unmount()
})

test('a second browser without a pairing claim cannot claim or tag another device as local', async () => {
  const hooks = hookRuntime()
  const storage = memoryStorage()
  const { module } = loadClient({ localStorage: storage }, hooks)
  const pairRequests = []
  globalThis.fetch = async (url, options = {}) => {
    if (url === '/portal/notifications/api/state') {
      return jsonResponse({
        ...CONNECTED_STATE,
        localDevice: null,
        devices: [],
        latestPairing: { status: 'DENIED', expiresAt: '2026-12-16T10:05:00Z' },
      })
    }
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    if (url === '/portal/notifications/api/pairings' && options.method === 'POST') {
      return jsonResponse({
        pairingId: 'pr_second',
        code: 'code-second',
        expiresAt: '2026-12-16T10:05:00Z',
        intentUri: 'intent://notifications/pair?code=code-second#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
      })
    }
    if (url.startsWith('/portal/notifications/api/pairings/')) {
      pairRequests.push(url)
      return jsonResponse({
        pairingId: 'pr_foreign',
        status: 'PAIRED',
        deviceId: 'dev_other_phone',
        device: CONNECTED_STATE.localDevice,
        expiresAt: '2026-12-16T10:05:00Z',
      })
    }
    return jsonResponse({}, 200)
  }
  const waiting = await renderUntil(hooks, module.NotificationsSection, tree =>
    collectElements(tree).some(node =>
      node.type === 'a' && textOf(node) === '开启本机通知'))
  assert.ok(fullText(waiting).includes('未开启'))
  assert.equal(fullText(waiting).includes('权限未授权'), false)
  assert.equal(pairRequests.some(url => url.includes('pr_foreign')), false)
  await hooks.unmount()
})

test('device list loads and fails independently from the local notification card', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({}, hooks)
  let devicesFail = true
  globalThis.fetch = async url => {
    if (url === '/portal/notifications/api/state') return jsonResponse(CONNECTED_STATE)
    if (url === '/portal/notifications/api/devices') {
      if (devicesFail) return jsonResponse({ error: 'E_FAILED' }, 503)
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    return jsonResponse({}, 200)
  }
  const failed = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('无法读取设备，请重试。'))
  assert.ok(fullText(failed).includes('已开启'))
  assert.ok(fullText(failed).includes('无法读取设备，请重试。'))
  devicesFail = false
  const retry = collectElements(failed).find(node =>
    node.type === 'button' && textOf(node) === '重试')
  assert.ok(retry)
  retry.props.onClick()
  const recovered = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('OPPO Find X8'))
  assert.ok(fullText(recovered).includes('OPPO Find X8'))
  await hooks.unmount()
})

test('a slow initial state load does not stay stuck when the silent refresh supersedes it', async () => {
  mock.timers.enable({ apis: ['setInterval'] })
  try {
    const hooks = hookRuntime()
    const { module } = loadClient({}, hooks)
    let stateCalls = 0
    let resolveInitial = null
    globalThis.fetch = async url => {
      if (url === '/portal/notifications/api/state') {
        stateCalls += 1
        if (stateCalls === 1) {
          return new Promise(resolve => {
            resolveInitial = () => resolve({
              ok: true,
              status: 200,
              async json() { return CONNECTED_STATE },
            })
          })
        }
        return jsonResponse(CONNECTED_STATE)
      }
      if (url === '/portal/notifications/api/devices') {
        return jsonResponse({ devices: CONNECTED_STATE.devices })
      }
      return jsonResponse({}, 200)
    }
    const initial = await hooks.render(module.NotificationsSection, {})
    assert.ok(fullText(initial).includes('正在读取通知状态…'))
    mock.timers.tick(3000)
    await settle()
    const afterSilent = await hooks.render(module.NotificationsSection, {})
    assert.ok(fullText(afterSilent).includes('已开启'))
    assert.equal(fullText(afterSilent).includes('正在读取通知状态…'), false)
    assert.ok(resolveInitial)
    resolveInitial()
    await settle()
    const afterInitial = await hooks.render(module.NotificationsSection, {})
    assert.ok(fullText(afterInitial).includes('已开启'))
    await hooks.unmount()
  } finally {
    mock.timers.reset()
  }
})

test('visible settings refreshes state periodically and recovers reconnecting to connected', async () => {
  mock.timers.enable({ apis: ['setInterval'] })
  try {
    const hooks = hookRuntime()
    const { module } = loadClient({}, hooks)
    let connected = false
    globalThis.fetch = async url => {
      if (url === '/portal/notifications/api/state') {
        return jsonResponse(connected
          ? CONNECTED_STATE
          : {
            ...CONNECTED_STATE,
            localDevice: { ...CONNECTED_STATE.localDevice, status: 'RECONNECTING' },
          })
      }
      if (url === '/portal/notifications/api/devices') {
        return jsonResponse({ devices: CONNECTED_STATE.devices })
      }
      return jsonResponse({}, 200)
    }
    const reconnecting = await renderUntil(hooks, module.NotificationsSection, tree =>
      fullText(tree).includes('重新连接中…'))
    assert.ok(fullText(reconnecting).includes('重新连接中…'))
    connected = true
    mock.timers.tick(3000)
    await settle()
    const recovered = await hooks.render(module.NotificationsSection, {})
    assert.ok(fullText(recovered).includes('已开启'))
    await hooks.unmount()
  } finally {
    mock.timers.reset()
  }
})

test('a stale in-flight state refresh cannot resurrect a closed local device', async () => {
  mock.timers.enable({ apis: ['setInterval'] })
  try {
    const hooks = hookRuntime()
    const { module } = loadClient({}, hooks)
    let stateCalls = 0
    let resolveStaleState = null
    globalThis.fetch = async (url, options = {}) => {
      if (url === '/portal/notifications/api/state') {
        stateCalls += 1
        if (stateCalls === 1) return jsonResponse(CONNECTED_STATE)
        if (stateCalls === 2) {
          return new Promise(resolve => {
            resolveStaleState = () => resolve({
              ok: true,
              status: 200,
              async json() { return CONNECTED_STATE },
            })
          })
        }
        return jsonResponse({ ...CONNECTED_STATE, localDevice: null, devices: [] })
      }
      if (url === '/portal/notifications/api/devices') {
        return jsonResponse({ devices: CONNECTED_STATE.devices })
      }
      if (url === '/portal/notifications/api/devices/dev_local'
          && options.method === 'DELETE') {
        return jsonResponse({ unbound: true })
      }
      if (url === '/portal/notifications/api/pairings' && options.method === 'POST') {
        return jsonResponse({
          pairingId: 'pr_after_close',
          code: 'code-after-close',
          expiresAt: '2026-12-16T10:05:00Z',
          intentUri: 'intent://notifications/pair?code=code-after-close#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end',
        })
      }
      return jsonResponse({}, 200)
    }
    const initial = await renderUntil(hooks, module.NotificationsSection, tree =>
      fullText(tree).includes('小米手机'))
    mock.timers.tick(3000)
    await settle()
    assert.ok(resolveStaleState)
    const closeButton = collectElements(initial).find(node =>
      node.type === 'button' && textOf(node) === '关闭本机通知')
    closeButton.props.onClick()
    const confirming = await hooks.render(module.NotificationsSection, {})
    const confirm = collectElements(confirming).find(node =>
      node.type === 'button' && textOf(node) === '确认关闭')
    confirm.props.onClick()
    await settle()
    resolveStaleState()
    await settle()
    const after = await hooks.render(module.NotificationsSection, {})
    assert.ok(fullText(after).includes('未开启'))
    assert.equal(fullText(after).includes('已开启'), false)
    await hooks.unmount()
  } finally {
    mock.timers.reset()
  }
})

test('unbind failure is reported inside the device row and close confirmation hides other actions', async () => {
  const hooks = hookRuntime()
  const { module } = loadClient({}, hooks)
  let resolveClose
  globalThis.fetch = async (url, options = {}) => {
    if (url === '/portal/notifications/api/state') return jsonResponse(CONNECTED_STATE)
    if (url === '/portal/notifications/api/devices') {
      return jsonResponse({ devices: CONNECTED_STATE.devices })
    }
    if (url === '/portal/notifications/api/devices/dev_other'
        && options.method === 'DELETE') {
      return jsonResponse({ error: 'E_FAILED' }, 500)
    }
    if (url === '/portal/notifications/api/devices/dev_local'
        && options.method === 'DELETE') {
      return new Promise(resolve => {
        resolveClose = () => resolve({
          ok: true,
          status: 200,
          async json() { return { unbound: true } },
        })
      })
    }
    return jsonResponse({}, 200)
  }
  const initial = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('小米手机'))
  const unbindButtons = collectElements(initial).filter(node =>
    node.type === 'button' && textOf(node) === '解绑')
  assert.equal(unbindButtons.length, 2)
  const unbindButton = unbindButtons[1]
  assert.ok(unbindButton.props.className.includes('mn-danger'))
  unbindButton.props.onClick()
  const confirming = await hooks.render(module.NotificationsSection, {})
  const confirmUnbind = collectElements(confirming).find(node =>
    node.type === 'button' && textOf(node) === '确认解绑')
  confirmUnbind.props.onClick()
  const failed = await renderUntil(hooks, module.NotificationsSection, tree =>
    fullText(tree).includes('解绑失败，请重试。'))
  const rowError = collectElements(failed).find(node =>
    typeof node.props?.className === 'string'
    && node.props.className.includes('mn-device-row-error'))
  assert.ok(rowError)
  assert.equal(textOf(rowError), '解绑失败，请重试。')
  assert.equal(collectElements(failed).some(node =>
    typeof node.props?.className === 'string'
    && node.props.className.includes('mn-notice')), false)

  const closeButton = collectElements(failed).find(node =>
    node.type === 'button' && textOf(node) === '关闭本机通知')
  assert.ok(closeButton)
  closeButton.props.onClick()
  const confirmingClose = await hooks.render(module.NotificationsSection, {})
  const confirmClose = collectElements(confirmingClose).find(node =>
    node.type === 'button' && textOf(node) === '确认关闭')
  assert.ok(confirmClose)
  assert.equal(collectElements(confirmingClose).some(node =>
    node.type === 'button' && textOf(node) === '发送测试通知'), false)
  confirmClose.props.onClick()
  const closing = await hooks.render(module.NotificationsSection, {})
  const closingButton = collectElements(closing).find(node =>
    node.type === 'button' && textOf(node) === '关闭中…')
  assert.ok(closingButton)
  assert.equal(closingButton.props.disabled, true)
  assert.equal(collectElements(closing).some(node =>
    node.type === 'button' && textOf(node) === '发送测试通知'), false)
  assert.ok(resolveClose)
  resolveClose()
  await settle()
  await hooks.unmount()
})

test('standalone presence reporter sends visible heartbeat and hidden beacon', async () => {
  mock.timers.enable({ apis: ['setInterval'] })
  try {
    const listeners = new Map()
    const calls = []
    const document = {
      visibilityState: 'visible',
      addEventListener(type, listener) {
        listeners.set(type, listener)
      },
      removeEventListener(type) {
        listeners.delete(type)
      },
    }
    globalThis.document = document
    const fakeWindow = {
      matchMedia: () => ({ matches: true }),
      addEventListener() {},
      removeEventListener() {},
    }
    globalThis.fetch = async (url, options = {}) => {
      calls.push([url, options])
      if (url === '/portal/notifications/api/state') {
        return jsonResponse({ supported: true, localDevice: { deviceId: 'dev_local' }, devices: [] })
      }
      return jsonResponse({}, 204)
    }
    const reactHooks = {
      createElement: (type, props, ...children) => ({ type, props, children }),
      useState: value => [value, () => {}],
      useEffect: () => {},
      useRef: value => ({ current: value }),
    }
    const { module } = loadClient(fakeWindow, reactHooks)
    const dispose = module.startPresenceReporter()
    await settle()
    assert.ok(calls.some(([url, options]) =>
      url === '/portal/notifications/api/presence'
      && options.body === '{"visible":true}'))
    const before = calls.length
    mock.timers.tick(5000)
    await settle()
    assert.ok(calls.length > before)
    document.visibilityState = 'hidden'
    listeners.get('visibilitychange')()
    await settle()
    assert.ok(calls.some(([url, options]) =>
      url === '/portal/notifications/api/presence'
      && options.body === '{"visible":false}'
      && options.keepalive === true))
    dispose()
    delete globalThis.document
  } finally {
    mock.timers.reset()
  }
})

test('presence reporter is inert outside standalone mode', () => {
  let called = false
  globalThis.fetch = async () => {
    called = true
    return jsonResponse({})
  }
  const fakeWindow = {
    matchMedia: () => ({ matches: false }),
    addEventListener() {},
    removeEventListener() {},
  }
  const { module } = loadClient(fakeWindow)
  const dispose = module.startPresenceReporter()
  assert.equal(called, false)
  dispose()
})
