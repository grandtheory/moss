// 火山引擎联网搜索：DSH ctx.web 的 search provider。
//
// 模型仍然只看到 DSH 的 web_search；本插件把请求变成一次火山 API 调用，
// 返回来源（URL/标题/摘要），不生成答案。密钥只从 Host 环境读取，
// 不写进仓库、不写日志。路由由出口策略决定：open.feedcoopapi.com 在
// NO_PROXY 与 mihomo 规则里直连。

export const name = 'moss-web-search'
export const inject = ['web']

const PROVIDER_ID = 'moss'
const ENDPOINT = 'https://open.feedcoopapi.com/search_api/web_search'
const COUNT_CAP = 10
const TIMEOUT_MS = 20000
const USER_AGENT = 'moss-web-search/1 (moss)'

// DSH 工具管线只给 HarnessError 保留 error.info.code；profile 里的
// @deepseek-ai/dsh-error 与 dsh 安装的是两份模块，instanceof 不成立。
// 因此 code 同时写进消息前缀，日志与工具结果都能看到稳定标记。
function providerError(message, code, cause) {
  const error = new Error(`[${code}] ${message}`)
  error.code = code
  if (cause !== undefined) error.cause = cause
  return error
}

const CREDENTIAL_CODES = new Set(['invalid_api_key', '10403', '100013'])
const QUOTA_CODES = new Set(['10406', '10407'])
const RATE_LIMIT_CODES = new Set(['700429'])
const KNOWN_CODES = new Set([...CREDENTIAL_CODES, ...QUOTA_CODES, ...RATE_LIMIT_CODES])

// 火山可能同时给出符号 Code 与数字 CodeN；符号串命中不了时再退到数字。
function apiErrorKey(apiError) {
  for (const raw of [apiError?.Code, apiError?.CodeN]) {
    const value = raw === undefined || raw === null ? '' : String(raw)
    if (value && KNOWN_CODES.has(value)) return value
  }
  return String(apiError?.Code || apiError?.CodeN || '')
}

function apiErrorCode(apiError) {
  const key = apiErrorKey(apiError)
  if (CREDENTIAL_CODES.has(key)) return 'WEB_PROVIDER_CREDENTIAL_MISSING'
  if (QUOTA_CODES.has(key)) return 'WEB_PROVIDER_QUOTA_EXHAUSTED'
  if (RATE_LIMIT_CODES.has(key)) return 'WEB_PROVIDER_RATE_LIMITED'
  return 'WEB_PROVIDER_ERROR'
}

function apiErrorMessage(apiError) {
  const key = apiErrorKey(apiError)
  if (CREDENTIAL_CODES.has(key)) {
    return '火山搜索鉴权失败：检查 WEB_SEARCH_KEY 是否来自联网搜索控制台且已开通'
  }
  if (QUOTA_CODES.has(key)) return '火山搜索免费额度已耗尽：下月重置或开通付费'
  if (RATE_LIMIT_CODES.has(key)) return '火山搜索触发限流：稍后重试或降低并发'
  return `火山搜索失败（${key || 'unknown'}）：${apiError?.Message ?? '未知错误'}`
}

function timeoutSignal(signal) {
  const timeout = AbortSignal.timeout(TIMEOUT_MS)
  if (!signal) return timeout
  if (typeof AbortSignal.any === 'function') return AbortSignal.any([signal, timeout])
  return timeout
}

export function mapVolcengineResponse(payload) {
  const result = payload?.Result
  const items = result?.WebResults
  // 零命中时上游可能省略 WebResults（或给 null）；Result 存在就按空结果处理。
  if (items == null && result && typeof result === 'object') {
    return { sources: [], truncated: false }
  }
  if (!Array.isArray(items)) {
    throw providerError('火山搜索响应缺少 Result.WebResults', 'WEB_PROVIDER_ERROR')
  }
  const seen = new Set()
  const sources = []
  for (const item of items) {
    const url = typeof item?.Url === 'string' ? item.Url.trim() : ''
    if (!url || seen.has(url)) continue
    seen.add(url)
    const source = { url }
    if (typeof item.Title === 'string' && item.Title) source.title = item.Title
    if (typeof item.Snippet === 'string' && item.Snippet) source.snippet = item.Snippet
    if (typeof item.Summary === 'string' && item.Summary) source.summary = item.Summary
    if (typeof item.PublishTime === 'string' && item.PublishTime) {
      source.publishedAt = item.PublishTime
    }
    sources.push(source)
  }
  return { sources, truncated: false }
}

/**
 * 执行一次火山搜索。导出给单元测试用；provider 用默认 fetch。
 */
export async function searchVolcengine(request, { key, signal, fetchImpl = fetch } = {}) {
  const query = typeof request?.query === 'string' ? request.query.trim() : ''
  if (!query) throw providerError('搜索词为空', 'WEB_PROVIDER_ERROR')
  if (!key) {
    throw providerError(
      '未配置 WEB_SEARCH_KEY：Host 环境缺少火山搜索密钥',
      'WEB_PROVIDER_CREDENTIAL_MISSING')
  }
  const requested = Number(request?.maxResults)
  const count = Math.max(1, Math.min(Number.isFinite(requested) && requested > 0 ? requested : 10, COUNT_CAP))

  let response
  try {
    response = await fetchImpl(ENDPOINT, {
      method: 'POST',
      headers: {
        'Authorization': `Bearer ${key}`,
        'Content-Type': 'application/json',
        'X-Traffic-Tag': 'skill_web_search_common',
        'User-Agent': USER_AGENT,
      },
      body: JSON.stringify({
        Query: query,
        SearchType: 'web',
        Count: count,
        NeedSummary: true,
      }),
      signal: timeoutSignal(signal),
    })
  } catch (error) {
    // 调用方取消要原样冒泡，不能伪装成超时。
    if (signal?.aborted) throw error
    if (error?.name === 'AbortError' || error?.name === 'TimeoutError') {
      throw providerError('火山搜索超时', 'WEB_PROVIDER_ERROR', error)
    }
    throw providerError(`火山搜索请求失败：${error?.message ?? error}`, 'WEB_PROVIDER_ERROR', error)
  }

  const authFailure = () => providerError(
    '火山搜索鉴权失败：检查 WEB_SEARCH_KEY 是否来自联网搜索控制台且已开通',
    'WEB_PROVIDER_CREDENTIAL_MISSING')

  let payload
  try {
    payload = await response.json()
  } catch (error) {
    if (response.status === 401 || response.status === 403) throw authFailure()
    throw providerError(`火山搜索返回非 JSON（HTTP ${response.status}）`, 'WEB_PROVIDER_ERROR', error)
  }
  const apiError = payload?.ResponseMetadata?.Error
  if (apiError) {
    throw providerError(apiErrorMessage(apiError), apiErrorCode(apiError))
  }
  if (!response.ok) {
    if (response.status === 401 || response.status === 403) throw authFailure()
    throw providerError(`火山搜索 HTTP ${response.status}`, 'WEB_PROVIDER_ERROR')
  }
  return mapVolcengineResponse(payload)
}

export function apply(ctx) {
  const key = () => (process.env.WEB_SEARCH_KEY ?? '').trim()
  // 插件同时挂在顶层和子代理 preset；同一个 Host 进程共享 ctx.web，
  // 第二次注册会抛 WEB_DUPLICATE_PROVIDER。已有同名 provider 就跳过。
  try {
    const existing = ctx.web.listProviders?.()?.search
    if (Array.isArray(existing) && existing.some(provider => provider.id === PROVIDER_ID)) return
  } catch {
    // listProviders 不可用时直接注册，下面仍兜住重复错误。
  }
  try {
    ctx.web.registerSearchProvider({
      id: PROVIDER_ID,
      title: 'Volcengine',
      description: {
        en: 'Volcengine web search; returns citeable sources only.',
        'zh-cn': '火山引擎联网搜索；只返回可引用的来源。',
      },
      available: () => Boolean(key()),
      ready: async () => Boolean(key()),
      search: async (request, signal) => {
        const started = Date.now()
        try {
          const result = await searchVolcengine(request, { key: key(), signal })
          ctx.logger?.info?.(
            `moss-web-search ok backend=moss resultCount=${result.sources.length} `
            + `qlen=${request?.query?.length ?? 0} latencyMs=${Date.now() - started}`)
          return result
        } catch (error) {
          ctx.logger?.warn?.(
            `moss-web-search failed backend=moss code=${error?.code ?? 'unknown'} `
            + `latencyMs=${Date.now() - started}`)
          throw error
        }
      },
    })
  } catch (error) {
    if (/already registered|duplicate/i.test(String(error?.message ?? error))) return
    throw error
  }
}
