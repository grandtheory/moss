/**
 * Moss-owned Host session controller for the DSH Web client.
 *
 * Replaces `@deepseek-ai/dsh-api-session-controller`'s Host half. Every method
 * the browser actually calls is backed by the Moss Web Control loopback API;
 * the DSH client half is reused unchanged, so the browser keeps its normal
 * session state machine.
 *
 * Phase 1: `prompt` returns `{accepted:true}` immediately, then appends the
 * final user/assistant events when Moss finishes the blocking turn. Token-level
 * streaming is not part of this slice.
 */
import { randomUUID } from 'node:crypto'
import { Service, type Context } from '@deepseek-ai/cordis'
import { createMessage } from '@deepseek-ai/dsh-llm'
import { bindTypertRemote, Remote, RemoteError } from '@deepseek-ai/dsh-typert-protocol'

type Json = Record<string, unknown>

const text = (value: string): Json[] => [{ type: 'text', text: value }]

/** 优先返回已开始但未结束的那一轮；没有则为下一轮编号。 */
function turnNumber(records: Json[]): number {
  const ended = new Set(
    records.filter(event => event['type'] === 'turn/end')
      .map(event => (event['data'] as Json | undefined)?.['turn']),
  )
  const starts = records.filter(event => event['type'] === 'turn/start')
  for (let index = starts.length - 1; index >= 0; index -= 1) {
    const turn = (starts[index]['data'] as Json | undefined)?.['turn']
    if (typeof turn === 'number' && !ended.has(turn)) return turn
  }
  return starts.length + 1
}

interface Follower {
  wake: () => void
  queue: Json[]
}

class MossSessionController extends Service {
  readonly typertRemote = bindTypertRemote(this, 'sessionController', { namespace: 'session' })

  private sessionId: string | undefined
  private createdAt = Date.now()
  private seq = -1
  private records: Json[] = []
  private running = false
  private pendingRpcId: string | undefined
  private followers = new Set<Follower>()
  private entered: Promise<Json> | undefined

  constructor(ctx: Context) {
    super(ctx, 'sessionController')
  }

  get currentSessionId(): string | undefined {
    return this.sessionId
  }

  private get cursor(): number {
    return this.seq
  }

  private requestControl(path: string, body?: Json): Promise<Json> {
    const base = process.env.MOSS_WEB_CONTROL_URL
    const token = process.env.MOSS_WEB_CONTROL_TOKEN
    if (base === undefined || base === '' || token === undefined || token === '') {
      return Promise.reject(new RemoteError(
        'gateway/service-unavailable',
        'moss web control is not configured',
        {},
      ))
    }
    return fetch(`${base}${path}`, {
      method: body === undefined ? 'GET' : 'POST',
      headers: {
        Authorization: `Bearer ${token}`,
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    }).then(async (response) => {
      const value = await response.json().catch(() => ({})) as Json
      if (!response.ok) {
        throw new RemoteError(
          'gateway/service-unavailable',
          `moss web control ${path}: ${response.status} ${String(value['error'] ?? '')}`.trim(),
          {},
        )
      }
      return value
    })
  }

  async ensureEntered(): Promise<Json> {
    this.entered ??= this.requestControl('/moss/web/enter', {})
    const info = await this.entered
    this.sessionId ??= info['sessionId'] as string
    return info
  }

  private modelSelection(): Json {
    return { provider: 'moss', model: 'mimo-v2.6-flash' }
  }

  private projectionValues(): Json {
    return {
      asOfSeq: this.cursor,
      values: {
        modelSelection: { lastUsed: this.modelSelection(), next: this.modelSelection() },
      },
    }
  }

  private summary(): Json {
    return {
      agentAvailable: true,
      sessionId: this.sessionId ?? 's_moss_pending',
      updatedAt: Date.now(),
      running: this.running,
      blank: this.records.length === 0,
      projections: { kind: 'sequenced', ...this.projectionValues() },
    }
  }

  private push(events: Json[]): void {
    for (const event of events) {
      // Runtime 的 durable user/message 不带 rpcId；补上后客户端才会用它
      // 去重自己刚发出的乐观消息，否则同一条消息会出现两次。
      if (event['type'] === 'user/message') {
        const data = event['data'] as Json | undefined
        const source = data?.['source'] as Json | undefined
        if (source?.['kind'] === 'user' && source['rpcId'] === undefined
          && this.pendingRpcId !== undefined) {
          source['rpcId'] = this.pendingRpcId
          this.pendingRpcId = undefined
        }
      }
      // 保留 Runtime 的 seq：事件里的 sourceEventSeqs 引用的是同一套编号，
      // 重新编号会让客户端判定“引用未来事件”。
      const rawSeq = event['seq']
      const seq = typeof rawSeq === 'number' && rawSeq >= 0 ? rawSeq : this.seq + 1
      // Runtime resume 会重放旧事件；同一个 seq 只保留一次。
      if (seq <= this.seq) continue
      this.seq = seq
      const rawTime = event['time']
      const wire = {
        ...event,
        seq,
        time: typeof rawTime === 'number' ? rawTime : Date.now(),
      }
      this.records.push(wire)
      for (const follower of this.followers) {
        follower.queue.push({ type: 'event', event: wire })
        follower.wake()
      }
    }
  }

  @Remote('list')
  async list(_request: Json, _signal?: AbortSignal): Promise<Json> {
    await this.ensureEntered()
    return { items: [this.summary()] }
  }

  @Remote('search')
  async search(request: Json, _signal?: AbortSignal): Promise<Json> {
    return { items: [], hasMore: false }
  }

  @Remote('create')
  async create(request: Json): Promise<Json> {
    await this.ensureEntered()
    const created = await this.requestControl('/moss/web/session/new', {})
    this.sessionId = created['sessionId'] as string
    this.createdAt = Date.now()
    this.seq = -1
    this.records = []
    this.running = false
    this.entered = Promise.resolve({
      sessionId: this.sessionId,
      principalId: 'web',
      displayName: 'Moss Web',
    })
    for (const follower of this.followers) {
      follower.queue.length = 0
      follower.wake()
    }
    return { sessionId: this.sessionId }
  }

  @Remote('selectModel')
  async selectModel(request: Json): Promise<Json> {
    return {
      selected: {
        provider: request['provider'] as string,
        model: request['model'] as string,
        ...(request['reasoningEffort'] === undefined
          ? {} : { reasoningEffort: request['reasoningEffort'] }),
      },
    }
  }

  @Remote
  async initializeDefaultModel(): Promise<void> {}

  @Remote('modelCatalog')
  async modelCatalog(): Promise<Json> {
    return {
      default: { provider: 'moss', model: 'mimo-v2.6-flash' },
      routableProviders: ['moss'],
      groups: [{
        id: 'moss',
        name: 'Moss',
        models: [{ id: 'mimo-v2.6-flash', name: 'MiMo V2.6 Flash' }],
      }],
      failures: [],
    }
  }

  @Remote
  canOpenWorkspacePath(): boolean {
    return false
  }

  @Remote('openWorkspacePath')
  async openWorkspacePath(request: Json): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss web', {})
  }

  @Remote('workspacePathApplications')
  async workspacePathApplications(request: Json): Promise<Json[]> {
    return []
  }

  @Remote('rename')
  async rename(request: Json): Promise<Json> {
    return { title: request['title'] as string, seq: this.cursor }
  }

  @Remote('fork')
  async fork(request: Json): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss web', {})
  }

  private assistantEvents(turn: number, body: string): Json[] {
    const now = Date.now()
    return [
      { type: 'step/start', data: { turn, step: 0 } },
      {
        type: 'assistant/message',
        surfaceOp: 'append',
        data: {
          turn,
          step: 0,
          stream: [
            { type: 'chunk', time: now, chunk: { type: 'block-start', index: 0, blockType: 'text' } },
            { type: 'text-chunks', time0: now, index: 0, dt: [], texts: [body] },
            {
              type: 'chunk', time: now,
              chunk: { type: 'block-end', index: 0, block: { type: 'text', text: body } },
            },
            { type: 'chunk', time: now, chunk: { type: 'finish', reason: { kind: 'stop' } } },
          ],
          message: createMessage({
            role: 'assistant',
            content: text(body),
            source: { kind: 'model', provider: 'moss', model: 'mimo-v2.6-flash' },
          }),
        },
      },
      { type: 'step/end', data: { turn, step: 0 } },
      { type: 'turn/end', data: { turn, reason: { kind: 'completed' } } },
    ]
  }

  @Remote('prompt')
  async prompt(request: Json, _signal?: AbortSignal): Promise<Json> {
    const content = (request['content'] as { type: string; text?: string }[] | undefined) ?? []
    const prompt = content.filter(part => part.type === 'text').map(part => part.text ?? '').join('\n')
    if (prompt.trim() === '') {
      throw new RemoteError('gateway/bad-request', 'empty prompt', {})
    }
    await this.ensureEntered()
    this.pendingRpcId = request['requestId'] as string | undefined
    this.running = true
    void this.runTurn(prompt)
    return { accepted: true }
  }

  /**
   * 本轮事件由 Control 以 NDJSON 流式返回，原样转给浏览器。
   *
   * DSH 客户端本来就认识 `turn/start`、`step/*`、`assistant/message`（含
   * reasoning / tool-call）、`tool/call`、`tool/result`、`turn/end`；这里不再合成
   * 事件，只做转发，工具和思考因此能在 UI 里实时出现。
   */
  private async runTurn(prompt: string): Promise<void> {
    let sawEnd = false
    let result: Json | undefined
    try {
      const base = process.env.MOSS_WEB_CONTROL_URL
      const token = process.env.MOSS_WEB_CONTROL_TOKEN
      if (base === undefined || base === '' || token === undefined || token === '') {
        throw new Error('moss web control is not configured')
      }
      const response = await fetch(`${base}/moss/web/prompt`, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${token}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ text: prompt }),
      })
      if (!response.ok) {
        const value = await response.json().catch(() => ({})) as Json
        throw new Error(
          `moss web control /moss/web/prompt: ${response.status} ${String(value['error'] ?? '')}`.trim(),
        )
      }
      if (response.body === null) {
        throw new Error('moss web control /moss/web/prompt: empty stream')
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''
      for (;;) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        let newline = buffer.indexOf('\n')
        while (newline >= 0) {
          const line = buffer.slice(0, newline).trim()
          buffer = buffer.slice(newline + 1)
          if (line !== '') {
            const message = JSON.parse(line) as Json
            if (message['type'] === 'event') {
              const event = message['event'] as Json
              if (event['type'] === 'turn/end') sawEnd = true
              this.push([event])
            } else if (message['type'] === 'result') {
              result = message
            }
          }
          newline = buffer.indexOf('\n')
        }
      }
      if (!sawEnd) {
        this.fallback(turnNumber(this.records), result)
      }
    } catch (failure) {
      if (!sawEnd) {
        const message = failure instanceof Error ? failure.message : String(failure)
        this.push(this.assistantEvents(turnNumber(this.records),
          `Moss 回合失败：${message}`))
      }
    } finally {
      this.running = false
    }
  }

  /** 内核没有给出 turn/end 时补一条终态，避免 UI 永远停在“进行中”。 */
  private fallback(turn: number, result: Json | undefined): void {
    const status = result?.['status'] as string | undefined
    const finalText = result?.['finalText'] as string | undefined
    const error = result?.['error'] as string | undefined
    if (status === 'FINISHED') {
      this.push(this.assistantEvents(turn, finalText ?? ''))
    } else {
      this.push(this.assistantEvents(turn,
        `本轮未完成（${status ?? 'UNKNOWN'}）${error ?? ''}`.trim()))
    }
  }

  @Remote('attachment')
  async attachment(request: Json): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss web', {})
  }

  @Remote('updateQueue')
  async updateQueue(request: Json): Promise<Json> {
    return { accepted: true }
  }

  @Remote('cancel')
  async cancel(request: Json): Promise<Json> {
    try {
      await this.requestControl('/moss/web/cancel', {})
    } catch {
      // Cancellation is best effort; the turn ending still settles the UI.
    }
    return { accepted: true }
  }

  private pageRecords(through?: number): Json[] {
    const records = through === undefined
      ? this.records
      : this.records.filter(event =>
        typeof event['seq'] !== 'number' || event['seq'] <= through)
    return records.map(event => ({ type: 'event', event }))
  }

  @Remote('page')
  async page(request: Json, _signal?: AbortSignal): Promise<Json> {
    return this.pageThrough(request['throughSeq'])
  }

  @Remote
  async events(request: Json, _signal?: AbortSignal): Promise<Json> {
    return this.pageThrough(request['throughSeq'])
  }

  /** 客户端要求“到某个 seq 为止”的页；末尾必须正好落在 throughSeq 上。 */
  private pageThrough(throughSeq: unknown): Json {
    if (throughSeq === -1) {
      return { records: [], hasMore: false, cursor: -1 }
    }
    if (throughSeq !== undefined && typeof throughSeq !== 'number') {
      throw new RemoteError('gateway/bad-request', 'throughSeq must be an integer', {})
    }
    if (throughSeq !== undefined && throughSeq > this.cursor) {
      throw new RemoteError(
        'gateway/bad-request',
        `session history cut ${throughSeq} exceeds ${this.cursor}`,
        {},
      )
    }
    const through = throughSeq as number | undefined
    return {
      records: this.pageRecords(through),
      hasMore: false,
      cursor: through === undefined ? this.cursor : through,
    }
  }

  @Remote({ mode: 'stream' })
  async *observeEvent(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    yield { type: 'ready' }
    await waitAborted(signal)
  }

  @Remote({ mode: 'stream' })
  async *observeProjections(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    yield { type: 'ready' }
    await waitAborted(signal)
  }

  private stateValue(): Json {
    return {
      cursor: this.cursor,
      active: true,
      running: this.running,
      queue: [],
      pendingInput: [],
    }
  }

  @Remote
  async state(request: Json): Promise<Json> {
    return this.stateValue()
  }

  @Remote({ mode: 'stream' })
  async *observeState(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    yield this.stateValue()
    await waitAborted(signal)
  }

  @Remote
  async wait(request: Json): Promise<Json> {
    return { reason: 'idle', state: this.stateValue(), output: { records: [], truncated: false } }
  }

  @Remote({ mode: 'stream' })
  async *follow(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    await this.ensureEntered()
    const follower: Follower = { wake: () => {}, queue: [] }
    let notify: (() => void) | undefined
    follower.wake = (): void => { notify?.() }
    this.followers.add(follower)
    try {
      yield {
        type: 'snapshot',
        header: {
          version: 1,
          id: this.sessionId,
          createdAt: this.createdAt,
          isSeeded: false,
        },
        cursor: this.cursor,
        records: this.pageRecords(),
        hasMore: false,
        projections: this.projectionValues(),
        assistantStream: { revision: 0 },
      }
      while (!signal.aborted) {
        if (follower.queue.length === 0) {
          await new Promise<void>((resolve) => {
            notify = resolve
            signal.addEventListener('abort', () => { notify = undefined; resolve() }, { once: true })
          })
          notify = undefined
          continue
        }
        const next = follower.queue.shift()
        if (next === undefined) continue
        yield next
      }
    } finally {
      this.followers.delete(follower)
    }
  }

  @Remote('projections')
  async projections(request: Json): Promise<null> {
    return null
  }

  @Remote({ mode: 'stream' })
  async *control(signal: AbortSignal): AsyncIterable<Json> {
    yield { type: 'baseline', value: { projections: {} } }
    await waitAborted(signal)
  }
}

function waitAborted(signal: AbortSignal): Promise<void> {
  if (signal.aborted) return Promise.resolve()
  return new Promise((resolve) => {
    signal.addEventListener('abort', () => { resolve() }, { once: true })
  })
}

export default MossSessionController
