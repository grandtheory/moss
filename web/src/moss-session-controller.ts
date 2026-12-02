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
import { createMessage, createUserMessage } from '@deepseek-ai/dsh-llm'
import { bindTypertRemote, Remote, RemoteError } from '@deepseek-ai/dsh-typert-protocol'

type Json = Record<string, unknown>

const text = (value: string): Json[] => [{ type: 'text', text: value }]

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
      this.seq += 1
      const wire = { ...event, seq: this.seq, time: Date.now() }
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

  private turnNumber(): number {
    return this.records.filter(event => event['type'] === 'turn/start').length + 1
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
    const rpcId = request['requestId'] as string
    const turn = this.turnNumber()
    await this.ensureEntered()
    this.running = true
    this.push([
      { type: 'turn/start', data: { turn } },
      {
        type: 'user/message',
        surfaceOp: 'append',
        data: createUserMessage({ content: text(prompt), source: { kind: 'user', rpcId } }),
      },
    ])
    void this.runTurn(turn, prompt)
    return { accepted: true }
  }

  private async runTurn(turn: number, prompt: string): Promise<void> {
    try {
      const result = await this.requestControl('/moss/web/prompt', { text: prompt })
      const status = result['status'] as string | undefined
      const finalText = result['finalText'] as string | undefined
      const error = result['error'] as string | undefined
      if (status === 'FINISHED') {
        this.push(this.assistantEvents(turn, finalText ?? ''))
      } else {
        this.push(this.assistantEvents(turn, `本轮未完成（${status ?? 'UNKNOWN'}）${error ?? ''}`.trim()))
      }
    } catch (failure) {
      const message = failure instanceof Error ? failure.message : String(failure)
      this.push(this.assistantEvents(turn, `Moss 回合失败：${message}`))
    } finally {
      this.running = false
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

  private pageRecords(): Json[] {
    return this.records.map(event => ({ type: 'event', event }))
  }

  @Remote('page')
  async page(request: Json, _signal?: AbortSignal): Promise<Json> {
    return { records: this.pageRecords(), hasMore: false, cursor: this.cursor }
  }

  @Remote
  async events(request: Json, _signal?: AbortSignal): Promise<Json> {
    return { records: this.pageRecords(), hasMore: false, cursor: this.cursor }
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
