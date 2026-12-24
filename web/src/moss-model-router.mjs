// Moss 模型路由插件：注册「自动」provider（moss/auto），按 DeepSeek 峰谷时段
// 把每个用户轮次委托给 xiaomi 或 deepseek 两个真实 pi-ai provider。
//
// 关键约束（见 docs/decisions/0040-model-provider-switch-and-auto-routing.md）：
// - 「自动」是 DSH LLM seam 上的正常 LlmAdapter，不写进 llm-pi-ai 的 providers；
// - 目标在 session/event 的 turn/start 冻结，轮内跨边界不切换，turn/end 清理；
// - 真实 provider 仍由 llm-pi-ai 拥有；这里只通过 ctx.llm.prepareCall 委托；
// - 缺 key 保留 MISSING_CREDENTIAL 失败码，只把文案换成界面定稿。
//
// 本文件同时被 web/src/install-profile.mjs 安装到 Web profile，并由 Maven 复制进
// DSH adapter 资源供 SDK/CLI 路径安装；不要在别处再抄一份。

export const name = 'moss-model-router'
export const inject = ['llm']

export const AUTO_PROVIDER = 'moss'
export const AUTO_MODEL = 'auto'
export const AUTO_DISPLAY_NAME = 'Moss'
export const AUTO_MODEL_NAME = '自动'
export const AUTO_CONTEXT_WINDOW = 1_000_000
export const AUTO_MODALITIES = Object.freeze(['text', 'image'])

export const TARGETS = Object.freeze({
  xiaomi: Object.freeze({
    key: 'xiaomi',
    provider: 'xiaomi',
    model: 'mimo-v2.6-flash',
    env: 'XIAOMI_API_KEY',
    label: 'MiMo V2.6 Flash',
  }),
  deepseek: Object.freeze({
    key: 'deepseek',
    provider: 'deepseek',
    model: 'deepseek-flash',
    env: 'DEEPSEEK_API_KEY',
    label: 'DeepSeek V4.1 Flash',
  }),
})

export const MISSING_KEY_MESSAGES = Object.freeze({
  autoOffPeak: '自动模式当前为 DeepSeek 非高峰时段，但未配置 DEEPSEEK_API_KEY。'
    + '请切换到 MiMo V2.6 Flash 后重试，或联系管理员配置密钥。',
  deepseek: 'DeepSeek 未配置 DEEPSEEK_API_KEY，本轮无法使用 DeepSeek V4.1 Flash。'
    + '请切换到 MiMo V2.6 Flash 后重试，或联系管理员配置密钥。',
  xiaomi: 'Xiaomi MiMo 未配置 XIAOMI_API_KEY，本轮无法使用 MiMo V2.6 Flash。'
    + '请切换到 DeepSeek V4.1 Flash 后重试，或联系管理员配置密钥。',
})

/**
 * 中国法定节假日（北京时间日期，YYYY-MM-DD）：2026、2027 写死；不动态维护，
 * 也不在线拉取。周六周日固定非高峰；未列入的日期按工作日 09:00–12:00 /
 * 14:00–18:00 高峰处理，以后忘了补表仍能正常工作。
 * 来源：国办发明电〔2025〕7号（2026）、国办发明电〔2026〕10号（2027）。
 * 周末本来就是非高峰，因此表内周末条目不影响判定，保留完整日期段便于核对。
 */
export const CN_HOLIDAYS = new Set([
  // 2026 元旦
  '2026-01-01', '2026-01-02', '2026-01-03',
  // 2026 春节
  '2026-02-15', '2026-02-16', '2026-02-17', '2026-02-18', '2026-02-19', '2026-02-20', '2026-02-21', '2026-02-22', '2026-02-23',
  // 2026 清明
  '2026-04-04', '2026-04-05', '2026-04-06',
  // 2026 劳动节
  '2026-05-01', '2026-05-02', '2026-05-03', '2026-05-04', '2026-05-05',
  // 2026 端午
  '2026-06-19', '2026-06-20', '2026-06-21',
  // 2026 中秋
  '2026-09-25', '2026-09-26', '2026-09-27',
  // 2026 国庆
  '2026-10-01', '2026-10-02', '2026-10-03', '2026-10-04', '2026-10-05', '2026-10-06', '2026-10-07',
  // 2027 元旦
  '2027-01-01', '2027-01-02', '2027-01-03',
  // 2027 春节
  '2027-02-05', '2027-02-06', '2027-02-07', '2027-02-08', '2027-02-09', '2027-02-10', '2027-02-11', '2027-02-12', '2027-02-13',
  // 2027 清明
  '2027-04-03', '2027-04-04', '2027-04-05',
  // 2027 劳动节
  '2027-05-01', '2027-05-02', '2027-05-03', '2027-05-04', '2027-05-05',
  // 2027 端午
  '2027-06-09',
  // 2027 中秋
  '2027-09-15',
  // 2027 国庆
  '2027-10-01', '2027-10-02', '2027-10-03', '2027-10-04', '2027-10-05', '2027-10-06', '2027-10-07',
])

const BEIJING_PARTS = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hourCycle: 'h23',
})

function beijingClock(instant) {
  const date = instant instanceof Date ? instant : new Date(instant)
  const parts = {}
  for (const part of BEIJING_PARTS.formatToParts(date)) {
    if (part.type !== 'literal') parts[part.type] = part.value
  }
  const year = Number(parts.year)
  const month = Number(parts.month)
  const day = Number(parts.day)
  const weekday = new Date(Date.UTC(year, month - 1, day)).getUTCDay()
  return {
    date: `${parts.year}-${parts.month}-${parts.day}`,
    weekday,
    minutes: Number(parts.hour) * 60 + Number(parts.minute),
  }
}

/**
 * DeepSeek 高峰窗口：北京时间周一至周五 [09:00,12:00) 与 [14:00,18:00)，
 * 且当天不是中国法定节假日。
 */
export function isDeepSeekPeak(instant) {
  const clock = beijingClock(instant)
  if (clock.weekday === 0 || clock.weekday === 6) return false
  if (CN_HOLIDAYS.has(clock.date)) return false
  return (clock.minutes >= 540 && clock.minutes < 720)
    || (clock.minutes >= 840 && clock.minutes < 1080)
}

/** 自动模式在给定时刻的目标：高峰走 MiMo，否则走 DeepSeek。 */
export function resolveAutoTarget(instant) {
  return isDeepSeekPeak(instant)
    ? { target: TARGETS.xiaomi, reason: 'peak' }
    : { target: TARGETS.deepseek, reason: 'off-peak' }
}

function logAuto(ctx, line) {
  ctx.logger?.info?.(line)
  // DSH 默认只把 ctx.logger 存入内存 buffer，不注册 console exporter；
  // 同步写 stderr，Host 日志才能读到每轮实际路由（不含 prompt/密钥）。
  console.error(line)
}

function failureChunk(code, message) {
  return {
    type: 'finish',
    reason: { kind: 'error', failure: { code, message } },
  }
}

/**
 * 让 pi-ai 的 replayedAssistant 校验通过：历史 assistant 的 source 规范为它
 * replayState 记录的真实 provider/model；没有 replayState 的 auto 历史记为当前目标。
 */
function mapMessages(messages, target) {
  return messages.map((message) => {
    if (message?.role !== 'assistant' || message.source?.kind !== 'model') return message
    const source = message.source
    const replayState = source.replayState
    const response = replayState?.response
    const hasResponse = replayState !== undefined
      && typeof response?.provider === 'string'
      && typeof response?.model === 'string'
    if (source.provider === AUTO_PROVIDER) {
      if (hasResponse
        && response.provider === target.provider
        && response.model === target.model) {
        return {
          ...message,
          source: {
            kind: 'model',
            provider: response.provider,
            model: response.model,
            replayState,
          },
        }
      }
      // 跨目标重放：不把旧目标的 reasoning 签名伪装给新目标。
      return {
        ...message,
        source: { kind: 'model', provider: target.provider, model: target.model },
      }
    }
    if (hasResponse) {
      // 非自动历史：生产路径 L1 的 forAdapter 已因 adapter 不同剥掉 replayState；
      // 这里直接调用 adapter 时也剥掉，保持显式边界一致。
      return {
        ...message,
        source: { kind: 'model', provider: source.provider, model: source.model },
      }
    }
    return message
  })
}

function replaceMissingCredential(stream, message) {
  return (async function* () {
    for await (const chunk of stream) {
      if (chunk?.type === 'finish'
        && chunk.reason?.kind === 'error'
        && chunk.reason.failure?.code === 'MISSING_CREDENTIAL') {
        yield {
          ...chunk,
          reason: {
            ...chunk.reason,
            failure: { ...chunk.reason.failure, message },
          },
        }
        continue
      }
      yield chunk
    }
  })()
}

function manualMissingMessage(options) {
  if (options?.provider === TARGETS.deepseek.provider && options?.model === TARGETS.deepseek.model) {
    return MISSING_KEY_MESSAGES.deepseek
  }
  if (options?.provider === TARGETS.xiaomi.provider && options?.model === TARGETS.xiaomi.model) {
    return MISSING_KEY_MESSAGES.xiaomi
  }
  return undefined
}

function autoMissingMessage(target, reason) {
  if (target.key === TARGETS.xiaomi.key) return MISSING_KEY_MESSAGES.xiaomi
  return reason === 'off-peak' ? MISSING_KEY_MESSAGES.autoOffPeak : MISSING_KEY_MESSAGES.deepseek
}

function pickControls(options) {
  const controls = {}
  for (const key of ['reasoningEffort', 'temperature', 'maxTokens', 'stop']) {
    if (options?.[key] !== undefined) controls[key] = options[key]
  }
  return controls
}

async function* streamAuto(ctx, options, turnTargets) {
  if (options?.provider !== AUTO_PROVIDER || options?.model !== AUTO_MODEL) {
    yield failureChunk('UNKNOWN_MODEL',
      `moss-model-router: unknown model ${options?.provider}/${options?.model}`)
    return
  }
  const record = typeof options.sessionId === 'string'
    ? turnTargets.get(options.sessionId)
    : undefined
  let target
  let reason
  if (record !== undefined) {
    target = record.target
    reason = record.reason
    if (!record.logged) {
      record.logged = true
      logAuto(ctx,
        `moss-model-router: auto session=${options.sessionId ?? 'unknown'} `
        + `turn=${record.turn ?? '?'} -> ${target.provider}/${target.model} (${reason})`)
    }
  } else {
    const decision = resolveAutoTarget(new Date())
    target = decision.target
    reason = decision.reason
    logAuto(ctx,
      `moss-model-router: auto session=${options.sessionId ?? 'unknown'} turn=live -> `
      + `${target.provider}/${target.model} (live)`)
  }

  let prepared
  try {
    prepared = await ctx.llm.prepareCall(
      { provider: target.provider, model: target.model, ...pickControls(options) },
      options.signal,
    )
  } catch (error) {
    yield failureChunk(
      typeof error?.code === 'string' && error.code.length > 0 ? error.code : 'INVALID_CONFIG',
      error?.code === 'MISSING_CREDENTIAL'
        ? autoMissingMessage(target, reason)
        : '自动模式无法准备目标 provider，请联系管理员检查模型配置。',
    )
    return
  }

  const mapped = {
    ...options,
    ...prepared.config,
    messages: mapMessages(options.messages ?? [], target),
  }
  const replacement = autoMissingMessage(target, reason)
  try {
    for await (const chunk of prepared.stream(mapped)) {
      if (chunk?.type === 'finish'
        && chunk.reason?.kind === 'error'
        && chunk.reason.failure?.code === 'MISSING_CREDENTIAL') {
        yield {
          ...chunk,
          reason: {
            ...chunk.reason,
            failure: { ...chunk.reason.failure, message: replacement },
          },
        }
        continue
      }
      yield chunk
    }
  } catch (error) {
    yield failureChunk(
      typeof error?.code === 'string' ? error.code : 'UNKNOWN',
      error?.message ?? String(error),
    )
  }
}

export function apply(ctx) {
  /** sessionId → { turn, target, reason, logged }，只在 turn/start 到 turn/end 之间有效。 */
  const turnTargets = new Map()

  ctx.on('session/event', (session, event) => {
    const sessionId = session?.id
    if (typeof sessionId !== 'string' || sessionId.length === 0) return
    if (event?.type === 'turn/start') {
      const decision = resolveAutoTarget(new Date())
      turnTargets.set(sessionId, {
        turn: event.data?.turn,
        target: decision.target,
        reason: decision.reason,
        logged: false,
      })
      return
    }
    if (event?.type === 'turn/end') {
      const record = turnTargets.get(sessionId)
      if (record !== undefined
        && (record.turn === undefined
          || event.data?.turn === undefined
          || record.turn === event.data.turn)) {
        turnTargets.delete(sessionId)
      }
    }
  })

  // 手动选择真实 provider 时的缺 key 文案；自动 provider 内层失败由 streamAuto 再替换。
  ctx.on('llm/stream', (options, next) => {
    const stream = next()
    const message = manualMissingMessage(options)
    return message === undefined ? stream : replaceMissingCredential(stream, message)
  })

  const adapter = {
    providerInfo(provider) {
      return { id: provider, name: AUTO_DISPLAY_NAME }
    },
    providerRetryPolicy() {
      return undefined
    },
    imageRequestPricing() {
      return undefined
    },
    imageRequestTarget(provider, model, image) {
      return {
        width: image.width,
        height: image.height,
        maxImageBytes: image.bytes,
        imageTargetBytes: image.bytes,
      }
    },
    listModels() {
      return Promise.resolve([{
        provider: AUTO_PROVIDER,
        id: AUTO_MODEL,
        name: AUTO_MODEL_NAME,
        inputModalities: [...AUTO_MODALITIES],
      }])
    },
    resolveModel(provider, model) {
      return Promise.resolve().then(() => {
        if (provider !== AUTO_PROVIDER || model !== AUTO_MODEL) {
          const error = new Error(`moss-model-router: unknown model ${provider}/${model}`)
          error.code = 'UNKNOWN_MODEL'
          throw error
        }
        return {
          provider: AUTO_PROVIDER,
          id: AUTO_MODEL,
          name: AUTO_MODEL_NAME,
          inputModalities: [...AUTO_MODALITIES],
          context: { contextWindow: AUTO_CONTEXT_WINDOW },
        }
      })
    },
    prepareCall(provider, model, signal) {
      return this.resolveModel(provider, model, signal).then(resolved => ({
        model: resolved,
        stream: options => streamAuto(ctx, options, turnTargets),
      }))
    },
    stream(options) {
      return streamAuto(ctx, options, turnTargets)
    },
  }

  ctx.llm.registerAdapter([AUTO_PROVIDER], adapter)
}
