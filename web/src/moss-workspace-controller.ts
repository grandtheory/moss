/**
 * Moss-owned Host workspace projection for the DSH Web client.
 *
 * The Web client enables its composer only when `workspace.sessionIds`
 * contains the current session. The real DSH workspace registry only knows
 * sessions created by the DSH session service, so Moss projects one workspace
 * whose member is whatever session `moss-session-controller` currently holds.
 */
import { Service, type Context } from '@deepseek-ai/cordis'
import { bindTypertRemote, Remote, RemoteError } from '@deepseek-ai/dsh-typert-protocol'

type Json = Record<string, unknown>

const WORKSPACE_ID = 'w_moss_default'

class MossWorkspaceController extends Service {
  readonly typertRemote = bindTypertRemote(this, 'workspaceController', { namespace: 'workspace' })

  constructor(ctx: Context) {
    super(ctx, 'workspaceController')
  }

  private sessionId(): string {
    const controller = this.ctx.get('sessionController') as { currentSessionId?: string } | undefined
    return controller?.currentSessionId ?? 's_moss_pending'
  }

  private view(): Json {
    const now = new Date().toISOString()
    return {
      workspaceId: WORKSPACE_ID,
      path: process.cwd(),
      title: '默认工作区',
      sessionIds: [this.sessionId()],
      createdAt: now,
      updatedAt: now,
    }
  }

  private unsupported(method: string): never {
    throw new RemoteError('gateway/bad-request', `workspace.${method} is not supported in moss web`, {})
  }

  @Remote('create')
  async create(): Promise<Json> {
    return { workspace: this.view(), created: true }
  }

  @Remote('initializeDefault')
  async initializeDefault(): Promise<Json> {
    return { workspace: this.view() }
  }

  @Remote('rename')
  async rename(): Promise<Json> {
    return this.unsupported('rename')
  }

  @Remote('delete')
  async delete(): Promise<Json> {
    return this.unsupported('delete')
  }

  @Remote('insertBefore')
  async insertBefore(): Promise<Json> {
    return { workspaceIds: [WORKSPACE_ID] }
  }

  @Remote('insertSessionBefore')
  async insertSessionBefore(): Promise<Json> {
    return { workspaceId: WORKSPACE_ID, sessionIds: [this.sessionId()] }
  }

  @Remote('archiveSession')
  async archiveSession(): Promise<Json> {
    return { archivedSessionIds: [] }
  }

  @Remote('unarchiveSession')
  async unarchiveSession(): Promise<Json> {
    return { archivedSessionIds: [] }
  }

  @Remote('pinSession')
  async pinSession(): Promise<Json> {
    return { pinnedSessionIds: [this.sessionId()] }
  }

  @Remote('unpinSession')
  async unpinSession(): Promise<Json> {
    return { pinnedSessionIds: [] }
  }

  /** Wait briefly for the session controller to establish the first session. */
  private async awaitSession(): Promise<void> {
    const controller = this.ctx.get('sessionController') as { ensureEntered?: () => Promise<unknown> } | undefined
    try {
      await controller?.ensureEntered?.()
    } catch {
      // The session list/follow path surfaces the same failure to the browser.
    }
  }

  @Remote({ mode: 'stream' })
  async *follow(signal: AbortSignal): AsyncIterable<Json> {
    await this.awaitSession()
    let projected = this.sessionId()
    yield {
      type: 'baseline',
      value: { items: [this.view()], archivedSessionIds: [], pinnedSessionIds: [] },
    }
    while (!signal.aborted) {
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, 250)
        signal.addEventListener('abort', () => { clearTimeout(timer); resolve() }, { once: true })
      })
      const current = this.sessionId()
      if (current === projected) continue
      projected = current
      yield { type: 'upsert', workspace: this.view() }
    }
  }
}

export default MossWorkspaceController
