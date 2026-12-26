import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { test } from 'node:test'

import {
  AUTO_MODEL,
  AUTO_MODEL_NAME,
  AUTO_PROVIDER,
  CN_HOLIDAYS,
  MISSING_KEY_MESSAGES,
  TARGETS,
  apply,
  isDeepSeekPeak,
  resolveAutoTarget,
} from '../src/moss-model-router.mjs'

const PLUGIN_URL = new URL('../src/moss-model-router.mjs', import.meta.url).href

function setNow(t, iso) {
  t.mock.timers.enable({ apis: ['Date'], now: new Date(iso) })
  t.after(() => t.mock.timers.reset())
}

function advanceTo(t, iso) {
  t.mock.timers.setTime(new Date(iso).getTime())
}

function createContext({ prepared } = {}) {
  const listeners = new Map()
  const logs = []
  const prepareCalls = []
  const registered = []
  const ctx = {
    logger: {
      info: (message) => logs.push(['info', message]),
      warn: (message) => logs.push(['warn', message]),
      debug: (message) => logs.push(['debug', message]),
    },
    on(name, handler) {
      if (!listeners.has(name)) listeners.set(name, [])
      listeners.get(name).push(handler)
    },
    llm: {
      registerAdapter(providers, adapter) {
        registered.push({ providers, adapter })
        return () => {}
      },
      prepareCall(config, signal) {
        prepareCalls.push({ config, signal })
        if (prepared === undefined) throw new Error('prepareCall not stubbed')
        return prepared(config, signal)
      },
    },
  }
  apply(ctx)
  const emit = (name, ...args) => {
    for (const handler of listeners.get(name) ?? []) handler(...args)
  }
  const streamWaterfall = (options, inner) => {
    const hooks = listeners.get('llm/stream') ?? []
    let index = 0
    const dispatch = () => {
      const hook = hooks[index++]
      if (hook === undefined) return inner()
      return hook(options, () => dispatch())
    }
    return dispatch()
  }
  return {
    ctx,
    logs,
    prepareCalls,
    adapter: registered[0]?.adapter,
    registered,
    emit,
    streamWaterfall,
  }
}

async function collect(iterable) {
  const chunks = []
  for await (const chunk of iterable) chunks.push(chunk)
  return chunks
}

function delegatedPrepared(recorded, chunks, configOverride = {}) {
  return (config, signal) => ({
    config: { ...config, ...configOverride },
    stream(options) {
      recorded.push({ config, signal, streamOptions: options })
      return (async function* () {
        for (const chunk of chunks) yield chunk
      })()
    },
  })
}

const BEIJING_WEEKDAY = '2026-12-24' // 周四

function beijingInstant(date, time) {
  return new Date(`${date}T${time}:00+08:00`)
}

// ---- T1 / T3：峰谷判定表与节假日 -----------------------------------------

test('T1 峰谷判定在边界、周末与节假日上按半开区间工作', () => {
  const cases = [
    ['08:59', false],
    ['09:00', true],
    ['11:59', true],
    ['12:00', false],
    ['13:59', false],
    ['14:00', true],
    ['17:59', true],
    ['18:00', false],
    ['18:01', false],
  ]
  const weekdays = ['2026-12-21', '2026-12-22', '2026-12-23', '2026-12-24', '2026-12-25']
  for (const date of weekdays) {
    for (const [time, peak] of cases) {
      const instant = beijingInstant(date, time)
      assert.equal(isDeepSeekPeak(instant), peak, `${date} ${time}`)
      const resolved = resolveAutoTarget(instant)
      assert.equal(resolved.reason, peak ? 'peak' : 'off-peak')
      assert.equal(resolved.target.key, peak ? TARGETS.xiaomi.key : TARGETS.deepseek.key)
    }
  }
  // 周末与节假日所有边界点都不是高峰
  for (const date of ['2026-12-26', '2026-12-27', '2026-10-01', '2027-06-09', '2027-09-15']) {
    for (const [time] of cases) {
      assert.equal(isDeepSeekPeak(beijingInstant(date, time)), false, `${date} ${time}`)
    }
  }
  assert.equal(resolveAutoTarget(beijingInstant('2026-10-01', '10:00')).target.key, 'deepseek')
})

test('T2 同一 Instant 在不同进程时区下判定一致', () => {
  const instant = '2026-12-24T02:00:00Z' // 北京 10:00，高峰
  const script = `
    import { resolveAutoTarget } from ${JSON.stringify(PLUGIN_URL)}
    const result = resolveAutoTarget(new Date(${JSON.stringify(instant)}))
    console.log(result.target.provider + '/' + result.target.model + ':' + result.reason)
  `
  const results = ['UTC', 'America/Los_Angeles', 'Asia/Shanghai'].map((tz) => {
    const output = execFileSync(process.execPath, ['--input-type=module', '-e', script], {
      env: { ...process.env, TZ: tz },
      encoding: 'utf8',
    })
    return output.trim()
  })
  assert.deepEqual(results, [
    'xiaomi/mimo-v2.6-flash:peak',
    'xiaomi/mimo-v2.6-flash:peak',
    'xiaomi/mimo-v2.6-flash:peak',
  ])
})

test('T3 节假日表覆盖 2026/2027 工作日，未知日期按星期/时段规则', () => {
  assert.ok(CN_HOLIDAYS.has('2026-10-01'))
  assert.ok(CN_HOLIDAYS.has('2026-02-16')) // 春节内的周一
  assert.ok(CN_HOLIDAYS.has('2027-10-01'))
  // 表内工作日任意时段都非高峰
  assert.equal(isDeepSeekPeak(beijingInstant('2026-02-16', '10:00')), false)
  assert.equal(isDeepSeekPeak(beijingInstant('2027-10-01', '15:00')), false)
  // 表外普通工作日：窗口内高峰，窗口外非高峰
  assert.equal(isDeepSeekPeak(beijingInstant('2026-12-25', '10:00')), true)
  assert.equal(isDeepSeekPeak(beijingInstant('2026-12-25', '12:30')), false)
  // 表外周末（含调休上班的周末）仍按非高峰
  assert.equal(isDeepSeekPeak(beijingInstant('2026-01-04', '10:00')), false)
})

// ---- T4：每轮冻结与 turn 生命周期 ----------------------------------------

test('T4 自动目标在 turn/start 冻结，跨边界不切换，turn/end 后重新解析', async (t) => {
  setNow(t, beijingInstant(BEIJING_WEEKDAY, '10:00').toISOString())
  const recorded = []
  const { adapter, emit } = createContext({
    prepared: delegatedPrepared(recorded, [
      { type: 'text-delta', index: 0, text: 'ok' },
      { type: 'finish', reason: { kind: 'stop' } },
    ]),
  })

  emit('session/event', { id: 's_1' }, { type: 'turn/start', data: { turn: 1 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_1', messages: [],
  }))
  assert.equal(recorded.at(-1).config.provider, 'xiaomi')
  assert.equal(recorded.at(-1).config.model, 'mimo-v2.6-flash')

  // 同一轮内跨过 12:00 边界，仍走 MiMo
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '12:30').toISOString())
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_1', messages: [],
  }))
  assert.equal(recorded.at(-1).config.provider, 'xiaomi')

  // 另一 session 在低谷开始，与 s_1 互不影响
  emit('session/event', { id: 's_2' }, { type: 'turn/start', data: { turn: 1 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_2', messages: [],
  }))
  assert.equal(recorded.at(-1).config.provider, 'deepseek')

  // s_1 轮结束，清理冻结目标；同一时刻再调用按 live 重新解析
  emit('session/event', { id: 's_1' }, { type: 'turn/end', data: { turn: 1 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_1', messages: [],
  }))
  assert.equal(recorded.at(-1).config.provider, 'deepseek')
  assert.equal(recorded.at(-1).config.model, 'deepseek-flash')

  // 下一轮重新判定：回到高峰时刻 -> MiMo
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '14:30').toISOString())
  emit('session/event', { id: 's_1' }, { type: 'turn/start', data: { turn: 2 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_1', messages: [],
  }))
  assert.equal(recorded.at(-1).config.provider, 'xiaomi')
})

// ---- T5：自动适配器目录与元数据 -----------------------------------------

test('T5 自动适配器始终列出 moss/auto 并返回能力元数据', async () => {
  const { adapter, registered } = createContext()
  assert.deepEqual(registered[0].providers, [AUTO_PROVIDER])
  assert.deepEqual(adapter.providerInfo('moss'), { id: 'moss', name: 'Moss' })

  const models = await adapter.listModels('moss')
  assert.deepEqual(models, [{
    provider: 'moss',
    id: 'auto',
    name: AUTO_MODEL_NAME,
    inputModalities: ['text', 'image'],
  }])

  const resolved = await adapter.resolveModel('moss', 'auto')
  assert.deepEqual(resolved, {
    provider: 'moss',
    id: 'auto',
    name: AUTO_MODEL_NAME,
    inputModalities: ['text', 'image'],
    context: { contextWindow: 1_000_000 },
  })

  await assert.rejects(
    () => adapter.resolveModel('moss', 'other'),
    (error) => error.code === 'UNKNOWN_MODEL',
  )

  // DSH LlmRuntime 直接调用 adapter 方法且无空值保护：补齐 LlmAdapter 默认行为。
  const prepared = await adapter.prepareCall('moss', 'auto')
  assert.equal(prepared.model.provider, 'moss')
  assert.equal(prepared.model.id, 'auto')
  assert.equal(typeof prepared.stream, 'function')
  assert.equal(adapter.imageRequestPricing('moss', 'auto'), undefined)
  const image = { width: 1024, height: 768, bytes: 1234 }
  assert.deepEqual(adapter.imageRequestTarget('moss', 'auto', image), {
    width: 1024,
    height: 768,
    maxImageBytes: 1234,
    imageTargetBytes: 1234,
  })
})

// ---- T6：目标委托与历史消息 replay 规范化 -------------------------------

test('T6 自动模式委托到目标 provider，并规范化历史 assistant 的 source/replayState', async (t) => {
  setNow(t, beijingInstant(BEIJING_WEEKDAY, '10:00').toISOString())
  const recorded = []
  const { adapter, emit } = createContext({
    prepared: delegatedPrepared(recorded, [{ type: 'finish', reason: { kind: 'stop' } }], {
      reasoningEffort: 'high',
      maxTokens: 8192,
    }),
  })
  emit('session/event', { id: 's_1' }, { type: 'turn/start', data: { turn: 1 } })

  const replayAuto = {
    response: {
      kind: 'pi-ai', version: 2, api: 'anthropic-messages',
      provider: 'xiaomi', model: 'mimo-v2.6-flash', stopReason: 'stop',
    },
    blocks: [],
  }
  const replayManual = {
    response: {
      kind: 'pi-ai', version: 2, api: 'anthropic-messages',
      provider: 'xiaomi', model: 'mimo-v2.6-flash', stopReason: 'stop',
    },
    blocks: [],
  }
  const user = { role: 'user', content: [{ type: 'text', text: 'hi' }] }
  const autoWithReplay = {
    role: 'assistant',
    content: [{ type: 'text', text: 'a' }],
    source: { kind: 'model', provider: 'moss', model: 'auto', replayState: replayAuto },
  }
  const autoWithoutReplay = {
    role: 'assistant',
    content: [{ type: 'text', text: 'b' }],
    source: { kind: 'model', provider: 'moss', model: 'auto' },
  }
  const manualWithReplay = {
    role: 'assistant',
    content: [{ type: 'text', text: 'c' }],
    source: { kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash', replayState: replayManual },
  }
  const manualPlain = {
    role: 'assistant',
    content: [{ type: 'text', text: 'd' }],
    source: { kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash' },
  }
  const messages = [user, autoWithReplay, autoWithoutReplay, manualWithReplay, manualPlain]

  const chunks = await collect(adapter.stream({
    provider: AUTO_PROVIDER,
    model: AUTO_MODEL,
    sessionId: 's_1',
    messages,
    temperature: 0.2,
  }))
  assert.deepEqual(chunks, [{ type: 'finish', reason: { kind: 'stop' } }])

  const call = recorded[0]
  assert.equal(call.config.provider, 'xiaomi')
  assert.equal(call.config.model, 'mimo-v2.6-flash')
  const mapped = call.streamOptions
  assert.equal(mapped.provider, 'xiaomi')
  assert.equal(mapped.model, 'mimo-v2.6-flash')
  assert.equal(mapped.reasoningEffort, 'high')
  assert.equal(mapped.maxTokens, 8192)
  assert.equal(mapped.temperature, 0.2)
  assert.equal(mapped.messages[0], user)
  assert.deepEqual(mapped.messages[1].source, {
    kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash', replayState: replayAuto,
  })
  assert.deepEqual(mapped.messages[2].source, {
    kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash',
  })
  // 手动历史 replayState：生产路径 forAdapter 已剥离；直接边界调用也剥离。
  assert.deepEqual(mapped.messages[3].source, {
    kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash',
  })
  assert.equal(mapped.messages[3].source.replayState, undefined)
  assert.equal(mapped.messages[4], manualPlain)

  // 切换到 deepseek 目标时：无 replay 的 auto 历史记为 deepseek；xiaomi 的
  // replayState 跨目标剥离，避免把旧目标的 reasoning 签名伪装给新目标。
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '12:30').toISOString())
  emit('session/event', { id: 's_2' }, { type: 'turn/start', data: { turn: 1 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_2',
    messages: [autoWithReplay, autoWithoutReplay, manualWithReplay, manualPlain],
  }))
  assert.equal(recorded.at(-1).config.provider, 'deepseek')
  assert.equal(recorded.at(-1).config.model, 'deepseek-flash')
  const crossTarget = recorded.at(-1).streamOptions.messages
  assert.deepEqual(crossTarget[0].source, {
    kind: 'model', provider: 'deepseek', model: 'deepseek-flash',
  })
  assert.equal(crossTarget[0].source.replayState, undefined)
  assert.deepEqual(crossTarget[1].source, {
    kind: 'model', provider: 'deepseek', model: 'deepseek-flash',
  })
  assert.deepEqual(crossTarget[2].source, {
    kind: 'model', provider: 'xiaomi', model: 'mimo-v2.6-flash',
  })
  assert.equal(crossTarget[2].source.replayState, undefined)
  assert.equal(crossTarget[3], manualPlain)
})

// ---- T7：缺 key 文案与不静默回退 -----------------------------------------

function missingCredentialPrepared(recorded, code = 'MISSING_CREDENTIAL') {
  return (config, signal) => ({
    config: { ...config },
    stream(options) {
      recorded.push({ config, signal, streamOptions: options })
      return (async function* () {
        yield {
          type: 'finish',
          reason: {
            kind: 'error',
            failure: { code, message: 'pi-ai original' },
          },
        }
      })()
    },
  })
}

test('T7 缺 key 文案按模式替换且只尝试目标 provider', async (t) => {
  const COPY = {
    autoOffPeak: '自动模式当前为 DeepSeek 非高峰时段，但未配置 DEEPSEEK_API_KEY。'
      + '请切换到 MiMo V2.6 Flash 后重试，或联系管理员配置密钥。',
    deepseek: 'DeepSeek 未配置 DEEPSEEK_API_KEY，本轮无法使用 DeepSeek V4.1 Flash。'
      + '请切换到 MiMo V2.6 Flash 后重试，或联系管理员配置密钥。',
    xiaomi: 'Xiaomi MiMo 未配置 XIAOMI_API_KEY，本轮无法使用 MiMo V2.6 Flash。'
      + '请切换到 DeepSeek V4.1 Flash 后重试，或联系管理员配置密钥。',
  }
  setNow(t, beijingInstant(BEIJING_WEEKDAY, '10:00').toISOString())
  const recorded = []
  const first = createContext({ prepared: missingCredentialPrepared(recorded) })
  first.emit('session/event', { id: 's_peak' }, { type: 'turn/start', data: { turn: 1 } })
  const peakChunks = await collect(first.adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_peak', messages: [],
  }))
  assert.equal(recorded.length, 1)
  assert.equal(recorded[0].config.provider, 'xiaomi')
  assert.equal(peakChunks[0].reason.failure.code, 'MISSING_CREDENTIAL')
  assert.equal(peakChunks[0].reason.failure.message, COPY.xiaomi)

  // 非高峰自动 -> deepseek，自动文案
  const secondRecorded = []
  const second = createContext({ prepared: missingCredentialPrepared(secondRecorded) })
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '12:30').toISOString())
  second.emit('session/event', { id: 's_off' }, { type: 'turn/start', data: { turn: 1 } })
  const offChunks = await collect(second.adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_off', messages: [],
  }))
  assert.equal(secondRecorded.length, 1)
  assert.equal(secondRecorded[0].config.provider, 'deepseek')
  assert.equal(offChunks[0].reason.failure.code, 'MISSING_CREDENTIAL')
  assert.equal(offChunks[0].reason.failure.message, COPY.autoOffPeak)

  // 轮外 live 非高峰也必须用自动模式文案，而不是手动 DeepSeek 文案
  const liveChunks = await collect(second.adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_live', messages: [],
  }))
  assert.equal(liveChunks[0].reason.failure.code, 'MISSING_CREDENTIAL')
  assert.equal(liveChunks[0].reason.failure.message, COPY.autoOffPeak)

  // 手动选择真实 provider：经 llm/stream wrapper 替换
  const manualDeep = await collect(second.streamWaterfall(
    { provider: 'deepseek', model: 'deepseek-flash' },
    () => missingCredentialPrepared([])({ provider: 'deepseek', model: 'deepseek-flash' }).stream({}),
  ))
  assert.equal(manualDeep[0].reason.failure.message, COPY.deepseek)
  assert.equal(manualDeep[0].reason.failure.code, 'MISSING_CREDENTIAL')

  const manualXiaomi = await collect(second.streamWaterfall(
    { provider: 'xiaomi', model: 'mimo-v2.6-flash' },
    () => missingCredentialPrepared([])({ provider: 'xiaomi', model: 'mimo-v2.6-flash' }).stream({}),
  ))
  assert.equal(manualXiaomi[0].reason.failure.message, COPY.xiaomi)

  // 其它错误原样透传
  const rate = await collect(second.streamWaterfall(
    { provider: 'deepseek', model: 'deepseek-flash' },
    () => missingCredentialPrepared([], 'RATE_LIMIT')({ provider: 'deepseek', model: 'deepseek-flash' }).stream({}),
  ))
  assert.equal(rate[0].reason.failure.code, 'RATE_LIMIT')
  assert.equal(rate[0].reason.failure.message, 'pi-ai original')

  // prepareCall 阶段失败也使用定稿文案，不暴露内部 provider id
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '10:00').toISOString())
  const prepareMissing = createContext({
    prepared: () => {
      const error = new Error('missing key for xiaomi/mimo-v2.6-flash')
      error.code = 'MISSING_CREDENTIAL'
      throw error
    },
  })
  const prepareChunks = await collect(prepareMissing.adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_prepare', messages: [],
  }))
  assert.equal(prepareChunks[0].reason.failure.code, 'MISSING_CREDENTIAL')
  assert.equal(prepareChunks[0].reason.failure.message, COPY.xiaomi)

  const prepareNoAdapter = createContext({
    prepared: () => {
      const error = new Error('no adapter for deepseek')
      error.code = 'NO_ADAPTER'
      throw error
    },
  })
  const noAdapterChunks = await collect(prepareNoAdapter.adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_no_adapter', messages: [],
  }))
  assert.equal(noAdapterChunks[0].reason.failure.code, 'NO_ADAPTER')
  assert.equal(noAdapterChunks[0].reason.failure.message.includes('deepseek'), false)
  assert.equal(noAdapterChunks[0].reason.failure.message.includes('xiaomi'), false)
})

// ---- T8：自动路由日志 ----------------------------------------------------

test('T8 自动路由记录实际 provider/model 与原因，不泄露内容或密钥', async (t) => {
  const XIAOMI_SENTINEL = 'sk-xiaomi-sentinel-do-not-log'
  const DEEPSEEK_SENTINEL = 'sk-deepseek-sentinel-do-not-log'
  process.env.XIAOMI_API_KEY = XIAOMI_SENTINEL
  process.env.DEEPSEEK_API_KEY = DEEPSEEK_SENTINEL
  t.after(() => {
    delete process.env.XIAOMI_API_KEY
    delete process.env.DEEPSEEK_API_KEY
  })
  setNow(t, beijingInstant(BEIJING_WEEKDAY, '10:00').toISOString())
  const recorded = []
  const { adapter, emit, logs } = createContext({
    prepared: delegatedPrepared(recorded, [{ type: 'finish', reason: { kind: 'stop' } }]),
  })
  emit('session/event', { id: 's_log' }, { type: 'turn/start', data: { turn: 7 } })
  // turn/start 本身不打印自动路由日志（手动模式的轮次也会发 turn/start）
  assert.equal(logs.length, 0)
  emit('session/event', { id: 's_manual' }, { type: 'turn/start', data: { turn: 1 } })
  assert.equal(logs.length, 0)
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_log',
    messages: [{ role: 'user', content: [{ type: 'text', text: 'PROMPT_SECRET_VALUE' }] }],
  }))
  // 同一轮多次 stream 只记录一次
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_log', messages: [],
  }))
  advanceTo(t, beijingInstant(BEIJING_WEEKDAY, '12:30').toISOString())
  emit('session/event', { id: 's_log2' }, { type: 'turn/start', data: { turn: 8 } })
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_log2', messages: [],
  }))
  // 轮外 live 调用
  await collect(adapter.stream({
    provider: AUTO_PROVIDER, model: AUTO_MODEL, sessionId: 's_aux', messages: [],
  }))

  const text = logs.map(([, message]) => message).join('\n')
  assert.match(text, /moss-model-router: auto session=s_log turn=7 -> xiaomi\/mimo-v2\.6-flash \(peak\)/)
  assert.match(text, /moss-model-router: auto session=s_log2 turn=8 -> deepseek\/deepseek-flash \(off-peak\)/)
  assert.match(text, /moss-model-router: auto session=s_aux turn=live -> deepseek\/deepseek-flash \(live\)/)
  assert.equal(text.split('session=s_log turn=7').length - 1, 1)
  assert.equal(text.includes('PROMPT_SECRET_VALUE'), false)
  assert.equal(text.includes(XIAOMI_SENTINEL), false)
  assert.equal(text.includes(DEEPSEEK_SENTINEL), false)
})
