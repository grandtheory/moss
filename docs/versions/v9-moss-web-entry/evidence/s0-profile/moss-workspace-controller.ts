/**
 * S0 spike: a Moss-owned Host workspace controller, narrowed to the `follow`
 * stream the browser reads. It projects exactly one workspace whose only
 * member is whatever Session the Moss session-controller currently holds.
 *
 * This exists because the DSH Web client derives "may I type?" from workspace
 * membership (`workspace.sessionIds.includes(sessionId)`), and the real
 * workspace registry only knows sessions created by the real DSH session
 * service. In v9 the Moss session controller must also own this projection.
 */
import { Service, type Context } from '@deepseek-ai/cordis'
import { bindTypertRemote, Remote } from '@deepseek-ai/dsh-typert-protocol'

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

  @Remote('create')
  async create(): Promise<Json> {
    return { workspace: this.view(), created: true }
  }

  @Remote('initializeDefault')
  async initializeDefault(): Promise<Json | undefined> {
    return { workspace: this.view() }
  }

  @Remote('rename')
  async rename(): Promise<Json> {
    return { workspace: this.view() }
  }

  @Remote('delete')
  async delete(): Promise<Json> {
    return { deleted: true }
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

  @Remote({ mode: 'stream' })
  async *follow(signal: AbortSignal): AsyncIterable<Json> {
    console.log('[moss-s0] workspace.follow')
    let projected = this.sessionId()
    yield {
      type: 'baseline',
      value: {
        items: [this.view()],
        archivedSessionIds: [],
        pinnedSessionIds: [],
      },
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
