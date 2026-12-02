/**
 * S0 spike: a Moss-owned Host session controller.
 *
 * Replaces `@deepseek-ai/dsh-api-session-controller` in the `moss-web`
 * profile. It is a stub: one in-memory Session, one fixed assistant reply per
 * prompt. The point is to verify that the unmodified DSH Web client boots,
 * renders, sends, replies, and starts a new Session against a replaced
 * controller. It does not touch Moss; v9 P1/P2 replace the stub's body with
 * calls to Moss Web Control.
 */
import { randomUUID } from 'node:crypto'
import { Service, type Context } from '@deepseek-ai/cordis'
import { createMessage, createUserMessage } from '@deepseek-ai/dsh-llm'
import { bindTypertRemote, Remote, RemoteError } from '@deepseek-ai/dsh-typert-protocol'

type Json = Record<string, unknown>

const text = (value: string): Json[] => [{ type: 'text', text: value }]

/** One event delivered to every open follow stream. */
interface Broadcast {
  readonly event: Json
}

class MossSessionController extends Service {
  readonly typertRemote = bindTypertRemote(this, 'sessionController', { namespace: 'session' })

  private sessionId = `s_moss_${randomUUID().slice(0, 8)}`
  private createdAt = Date.now()
  private seq = -1
  private records: Json[] = []
  private running = false
  private followers = new Set<{ wake: () => void; queue: Broadcast[] }>()

  constructor(ctx: Context) {
    super(ctx, 'sessionController')
  }

  get currentSessionId(): string {
    return this.sessionId
  }

  private get cursor(): number {
    return this.seq
  }

  private push(events: Json[]): void {
    for (const event of events) {
      this.seq += 1
      const wire = { ...event, seq: this.seq, time: Date.now() }
      this.records.push(wire)
      for (const follower of this.followers) {
        follower.queue.push({ event: wire })
        follower.wake()
      }
    }
  }

  private modelSelection(): Json {
    return { provider: 'moss', model: 'mimo-v2.6-flash' }
  }

  private summary(): Json {
    return {
      agentAvailable: true,
      sessionId: this.sessionId,
      updatedAt: Date.now(),
      running: this.running,
      blank: this.records.length === 0,
      projections: {
        kind: 'sequenced',
        asOfSeq: this.cursor,
        values: {
          modelSelection: { lastUsed: this.modelSelection(), next: this.modelSelection() },
        },
      },
    }
  }

  @Remote('list')
  async list(_request: Json, _signal?: AbortSignal): Promise<Json> {
    console.log('[moss-s0] list')
    return { items: [this.summary()] }
  }

  @Remote('search')
  async search(_request: Json, _signal?: AbortSignal): Promise<Json> {
    return { items: [], hasMore: false }
  }

  @Remote('create')
  async create(request: Json): Promise<Json> {
    console.log('[moss-s0] create ' + JSON.stringify(request))
    this.sessionId = `s_moss_${randomUUID().slice(0, 8)}`
    this.createdAt = Date.now()
    this.seq = -1
    this.records = []
    this.running = false
    for (const follower of this.followers) {
      follower.queue.length = 0
      follower.wake()
    }
    return { sessionId: this.sessionId }
  }

  @Remote('selectModel')
  async selectModel(request: Json): Promise<Json> {
    console.log('[moss-s0] selectModel ' + JSON.stringify(request))
    return {
      selected: {
        provider: request['provider'] as string,
        model: request['model'] as string,
        ...(request['reasoningEffort'] === undefined ? {} : { reasoningEffort: request['reasoningEffort'] }),
      },
    }
  }

  @Remote
  async initializeDefaultModel(): Promise<void> {}

  @Remote('modelCatalog')
  async modelCatalog(): Promise<Json> {
    console.log('[moss-s0] modelCatalog')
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
  async openWorkspacePath(): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss-web S0', {})
  }

  @Remote('workspacePathApplications')
  async workspacePathApplications(): Promise<Json[]> {
    return []
  }

  @Remote('rename')
  async rename(request: Json): Promise<Json> {
    return { title: request['title'] as string, seq: this.cursor }
  }

  @Remote('fork')
  async fork(): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss-web S0', {})
  }

  @Remote('prompt')
  async prompt(request: Json, _signal?: AbortSignal): Promise<Json> {
    console.log('[moss-s0] prompt ' + JSON.stringify(request).slice(0, 200))
    const content = (request['content'] as { type: string; text?: string }[] | undefined) ?? []
    const prompt = content.filter(part => part.type === 'text').map(part => part.text ?? '').join('\n') || '(empty)'
    const rpcId = request['requestId'] as string
    const turn = this.records.filter(event => event['type'] === 'turn/start').length + 1
    const reply = `Moss S0 stub reply to: ${prompt}`

    this.running = true
    this.push([
      { type: 'turn/start', data: { turn } },
      {
        type: 'user/message',
        surfaceOp: 'append',
        data: createUserMessage({ content: text(prompt), source: { kind: 'user', rpcId } }),
      },
      { type: 'step/start', data: { turn, step: 0 } },
      {
        type: 'assistant/message',
        surfaceOp: 'append',
        data: {
          turn,
          step: 0,
          stream: [
            { type: 'chunk', time: Date.now(), chunk: { type: 'block-start', index: 0, blockType: 'text' } },
            { type: 'text-chunks', time0: Date.now(), index: 0, dt: [], texts: [reply] },
            {
              type: 'chunk', time: Date.now(),
              chunk: { type: 'block-end', index: 0, block: { type: 'text', text: reply } },
            },
            { type: 'chunk', time: Date.now(), chunk: { type: 'finish', reason: { kind: 'stop' } } },
          ],
          message: createMessage({
            role: 'assistant',
            content: text(reply),
            source: { kind: 'model', provider: 'moss', model: 'mimo-v2.6-flash' },
          }),
        },
      },
      { type: 'step/end', data: { turn, step: 0 } },
      { type: 'turn/end', data: { turn, reason: { kind: 'completed' } } },
    ])
    this.running = false
    return { accepted: true }
  }

  @Remote('attachment')
  async attachment(): Promise<never> {
    throw new RemoteError('gateway/bad-request', 'unsupported in moss-web S0', {})
  }

  @Remote('updateQueue')
  async updateQueue(): Promise<Json> {
    return { accepted: true }
  }

  @Remote('cancel')
  async cancel(): Promise<Json> {
    this.running = false
    return { accepted: true }
  }

  @Remote('page')
  async page(request: Json, _signal?: AbortSignal): Promise<Json> {
    console.log('[moss-s0] page ' + JSON.stringify(request))
    return { records: [], hasMore: false, cursor: this.cursor }
  }

  @Remote
  async events(request: Json, _signal?: AbortSignal): Promise<Json> {
    return { records: [], hasMore: false, cursor: this.cursor }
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

  @Remote
  async state(request: Json): Promise<Json> {
    console.log('[moss-s0] state')
    return { cursor: this.cursor, active: true, running: this.running, queue: [], pendingInput: [] }
  }

  @Remote({ mode: 'stream' })
  async *observeState(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    yield { cursor: this.cursor, active: true, running: this.running, queue: [], pendingInput: [] }
    await waitAborted(signal)
  }

  @Remote
  async wait(request: Json): Promise<Json> {
    return {
      reason: 'idle',
      state: { cursor: this.cursor, active: true, running: this.running, queue: [], pendingInput: [] },
      output: { records: [], truncated: false },
    }
  }

  @Remote({ mode: 'stream' })
  async *follow(request: Json, signal: AbortSignal): AsyncIterable<Json> {
    console.log('[moss-s0] follow ' + JSON.stringify(request))
    const follower = { wake: (): void => {}, queue: [] as Broadcast[] }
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
        records: this.records.map(event => ({ type: 'event', event })),
        hasMore: false,
        projections: {
          asOfSeq: this.cursor,
          values: {
            modelSelection: { lastUsed: this.modelSelection(), next: this.modelSelection() },
          },
        },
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
        yield { type: 'event', event: next.event }
      }
    } finally {
      this.followers.delete(follower)
    }
  }

  @Remote('projections')
  async projections(request: Json): Promise<null> {
    console.log('[moss-s0] projections ' + JSON.stringify(request))
    return null
  }

  @Remote({ mode: 'stream' })
  async *control(signal: AbortSignal): AsyncIterable<Json> {
    console.log('[moss-s0] control')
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
