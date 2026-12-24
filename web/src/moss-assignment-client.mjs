// Tool/plugin 侧的 Assignment Control 客户端。
// request 由调用方注入，保持各工具原有的回环 URL / 超时 / 错误映射。

function requireId(value, field) {
  if (typeof value !== 'string' || value.trim() === '') {
    throw new Error(`assignment control: missing ${field}`)
  }
  return value
}

function assignmentPath(assignmentId, action) {
  return `/moss/web/assignments/${encodeURIComponent(assignmentId)}/${action}`
}

// 单节点内置 server 的投递租约：写 dispatched 时给出，过期未 ack 由阶段派生/对账判 UNKNOWN。
const DELIVERY_LEASE_MS = 5 * 60 * 1000

/**
 * 派发前创建 Assignment 并写 dispatched 事实。返回 assignmentId 与 messageId。
 */
export async function beginAssignment({
  request,
  actorSessionId,
  targetSessionId,
  requestId,
  mode,
  title,
  messageId,
  nodeId = 'server',
  signal,
}) {
  const body = {
    requestId: requireId(requestId, 'requestId'),
    actorSessionId: requireId(actorSessionId, 'actorSessionId'),
    targetSessionId: requireId(targetSessionId, 'targetSessionId'),
    mode,
    nodeId,
    ...(typeof title === 'string' && title.trim() !== '' ? { title } : {}),
    ...(typeof messageId === 'string' && messageId.trim() !== '' ? { briefMessageId: messageId } : {}),
  }
  const created = await request('POST', '/moss/web/assignments', body, signal)
  const assignmentId = created?.assignment?.assignmentId
  if (typeof assignmentId !== 'string' || assignmentId.trim() === '') {
    throw new Error('assignment control: create returned no assignmentId')
  }
  try {
    await request('POST', assignmentPath(assignmentId, 'delivery'), {
      action: 'dispatched',
      nodeId,
      leaseExpiresAt: new Date(Date.now() + DELIVERY_LEASE_MS).toISOString(),
    }, signal)
  } catch (error) {
    // 已建账但投递事实失败：记取消原因，避免留下无法解释的 QUEUED。
    try {
      await request('POST', assignmentPath(assignmentId, 'cancel'),
        { reason: 'delivery-failed' })
    } catch {
      // 补偿失败不掩盖原始投递错误。
    }
    throw error
  }
  return { assignmentId }
}

export async function ackAssignment({ request, assignmentId, signal }) {
  await request('POST', assignmentPath(assignmentId, 'delivery'),
    { action: 'acked' }, signal)
}

export async function failAssignment({ request, assignmentId, failureCode = 'delivery-failed' }) {
  try {
    await request('POST', assignmentPath(assignmentId, 'delivery'),
      { action: 'failed', failureCode })
  } catch {
    // delivery 失败事实尽力写；取消事实仍继续尝试。
  }
  try {
    await request('POST', assignmentPath(assignmentId, 'cancel'),
      { reason: failureCode })
  } catch {
    // best-effort：调用方已经要返回原始投递失败。
  }
}

export async function cancelAssignment({ request, assignmentId, reason }) {
  if (typeof assignmentId !== 'string' || assignmentId === '') return
  await request('POST', assignmentPath(assignmentId, 'cancel'), { reason })
}

export async function findAssignmentByRequestId({ request, requestId, signal }) {
  if (typeof requestId !== 'string' || requestId === '') return undefined
  const result = await request('GET',
    `/moss/web/assignments?requestId=${encodeURIComponent(requestId)}`, undefined, signal)
  const first = Array.isArray(result?.assignments) ? result.assignments[0] : undefined
  return typeof first?.assignmentId === 'string' ? first.assignmentId : undefined
}
