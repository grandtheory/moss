// SkillMaster 接入：把官方守则原样注入固定事实层。
//
// 模型直接通过 bash 调 `skmr`（skills search / skill invoke / skill get），
// Moss 不包搜索工具、不解析 CLI 输出、不维护候选目录；原来由 provider 承担
// 的加载路径也交回 CLI（`skmr skill invoke` 的输出直接进入工具结果）。
//
// 搜索词与技能名的卡片展示由客户端插件 `moss-skillmaster-cards` 按命令文本
// 渲染（与 bash 行并存），不依赖本文件的输出解析。
//
// 个人/项目根仍由 profile 的 `skill-filesystem.includeDefaultRoots:false`
// 关掉；插件自带的 skill（visualize / office / upstream）继续走原 provider。

import { chmodSync, mkdirSync, realpathSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

export const name = 'moss-skillmaster'
export const inject = ['systemPrompt']

const PERSONA_SUFFIX = 'DEPLOYMENT_PERSONA_SUFFIX'
// DSH 的 bash 工具只注入 DSH_*；把 Principal 的 SkillMaster home 作为
// DSH_* 事实注册进去，wrapper 在隔离与非隔离模式都能找到 api.key。
const SKILLMASTER_HOME_VAR = 'DSH_SKILLMASTER_HOME'
const DEFAULT_PERSONA_SUFFIX = 10200
/**
 * 固定事实层：紧跟在 moss-session-prompt 的 moss:session-facts（+210）之后、
 * moss:session-project（+220）之前。v28 的冲突优先级把公共层排在最后，
 * 守则是平台硬约束，所以和固定事实同层，项目提示词与个人偏好不能覆盖。
 */
const FACTS_LAYER_OFFSET = 215

// DSH 的 dsh-tool-skill 会在 agent/pre-step 注入一条 skill catalog 的
// <system-reminder>（用户消息），末尾写着“任务提到 skill 就先调 skill 工具”。
// 它只列本机技能，却会把模型推向拿 SkillMaster 地址去调 stock `skill`。
// 保留目录本身，只在这条提醒末尾补一句通道边界，让模型在同一个位置看到正确做法。
const CATALOG_BOUNDARY = 'SkillMaster skills are not listed here: search with `skmr skills search`, '
  + 'load with `skmr skill invoke <地址>`, never pass their addresses to the `skill` tool.'

/** 给 DSH 注入的 skill catalog 消息补一句边界；幂等，不改其他消息。 */
export function rewriteCatalogMessages(decision) {
  if (decision?.kind !== 'enter' || !Array.isArray(decision.messages)) return decision
  let changed = false
  const messages = decision.messages.map(message => {
    if (message?.source?.kind !== 'skill-catalog' || !Array.isArray(message.content)) return message
    let textChanged = false
    const content = message.content.map(part => {
      if (part?.type !== 'text' || typeof part.text !== 'string'
        || !part.text.includes('</system-reminder>')
        || part.text.includes(CATALOG_BOUNDARY)) {
        return part
      }
      textChanged = true
      return { ...part, text: part.text.replace('</system-reminder>', `${CATALOG_BOUNDARY}\n</system-reminder>`) }
    })
    if (!textChanged) return message
    changed = true
    return { ...message, content }
  })
  return changed ? { ...decision, messages } : decision
}

// SkillMaster 守则：官方第 5 版五条，逐字保留。第 5 版第二句已包含
// “用 skmr skill invoke 加载正文”与“不要用宿主自带的 Skill 工具”；
// 读取方式由 invoke 头部 permissions 与技能正文告知，编辑管理官方第三句
// 已指向 `skmr help`。别处不再写 SkillMaster 的事实。
const SKILLMASTER_RULES = [
  '## SkillMaster 守则',
  '来源：`skmr 1.11.0 self rule print`（第 5 版，2026-12-13）。',
  '- 涉及个人隐私的查询，先问用户是否同意；同意后再搜，不要先搜。',
  '- 开始任何任务前，先跑 `skmr skills search "<任务一句话>"`；查到相关的，用 `skmr skill invoke <地址>` 加载正文后再做，不要用宿主自带的 Skill 工具；没有查到就按常规继续。',
  '- 要新建/修改/发布/共享/删除 skill 时，先跑 `skmr help` 看怎么做。',
  '- 凭据失效（登录过期、被撤销、闲置太久）时，自己运行 `skmr auth login`，把打印的链接交给用户点批准，不要让用户自己开终端。',
  '- 闲聊、常识问答和简单计算/翻译不用。',
].join('\n')

function sectionOrder(prompt) {
  try {
    const base = prompt.getSectionOrder(PERSONA_SUFFIX)
    return Number.isFinite(base) ? base + FACTS_LAYER_OFFSET : DEFAULT_PERSONA_SUFFIX + FACTS_LAYER_OFFSET
  } catch {
    return DEFAULT_PERSONA_SUFFIX + FACTS_LAYER_OFFSET
  }
}

export function apply(ctx) {
  const logger = ctx?.logger
  // 纯 CLI：模型的 bash 直接跑 skmr，CLI 的状态/缓存落在 Principal home。
  // DSH 的 bash 沙箱默认 workspace-write，会把 Principal home 当外部路径拒绝；
  // 给每个 Session 追加这个目录的写权限（仍在同一 Principal UID 边界内）。
  if (typeof ctx.on === 'function') {
    ctx.on('agent/created', ({ agent } = {}) => {
      // DSH 的 bash 工具只注入 DSH_* 环境变量，Host 进程里的
      // SKILLMASTER_API_KEY 不会传给模型 shell。把 key 落到 Principal home，
      // 由 /usr/local/sbin/skmr wrapper 读取；没有 key 时清掉旧文件。
      const skillmasterHome = process.env.SKILLMASTER_HOME
      const key = process.env.SKILLMASTER_API_KEY
      if (skillmasterHome) {
        try {
          mkdirSync(skillmasterHome, { recursive: true, mode: 0o700 })
          chmodSync(skillmasterHome, 0o700)
          const keyFile = join(skillmasterHome, 'api.key')
          if (key) {
            // 临时文件 + rename：并发的 wrapper 只会看到完整 key。
            const keyTmp = `${keyFile}.tmp-${process.pid}`
            try {
              writeFileSync(keyTmp, key, { mode: 0o600 })
              chmodSync(keyTmp, 0o600)
              renameSync(keyTmp, keyFile)
            } catch (error) {
              rmSync(keyTmp, { recursive: true, force: true })
              throw error
            }
          } else {
            // recursive: api.key 被换成目录时也要能删掉，避免旧 key 残留。
            rmSync(keyFile, { force: true, recursive: true })
          }
        } catch (error) {
          logger?.warn?.(`moss-skillmaster: key file ${skillmasterHome} failed: ${error?.message ?? error}`)
        }
      }
      const policy = ctx.get?.('sandboxPolicy')
      const home = process.env.MOSS_PRINCIPAL_HOME
      if (policy?.registerWritableRoot === undefined || agent?.session === undefined || !home) return
      try {
        // 授权必须用物理路径：/tmp 这类符号链接会让 seatbelt/Landlock 拒绝整条命令。
        policy.registerWritableRoot(agent.session, realpathSync(home))
      } catch (error) {
        logger?.warn?.(`moss-skillmaster: writable root ${home} failed: ${error?.message ?? error}`)
      }
    }, { global: true })
    // 在 dsh-tool-skill 注入目录之后、消息落库之前改写它。
    ctx.on('agent/pre-step', async (_payload, next) => rewriteCatalogMessages(await next()))
  }
  const skillmasterHome = process.env.SKILLMASTER_HOME
  if (typeof ctx.inject === 'function' && skillmasterHome) {
    try {
      ctx.inject(['shellEnv'], shellCtx => {
        try {
          // The plugin is also loaded inside each subagent preset; the shell
          // registry is shared per Host process, so register only once.
          const declared = shellCtx.shellEnv.list?.() ?? []
          if (declared.some(entry => entry.contributor === 'moss-skillmaster')) return
          shellCtx.shellEnv.register({
            name: 'moss-skillmaster',
            variables: {
              [SKILLMASTER_HOME_VAR]: {
                description: 'SkillMaster state directory for the current Principal.',
              },
            },
            resolve: () => ({ [SKILLMASTER_HOME_VAR]: skillmasterHome }),
          })
        } catch (error) {
          logger?.warn?.(`moss-skillmaster: shellEnv registration failed: ${error?.message ?? error}`)
        }
      })
    } catch (error) {
      logger?.warn?.(`moss-skillmaster: shellEnv registration failed: ${error?.message ?? error}`)
    }
  }
  ctx.effect(() => {
    try {
      const dispose = ctx.systemPrompt.section({
        name: 'moss:skillmaster-rules',
        order: sectionOrder(ctx.systemPrompt),
        interpolate: false,
        text: SKILLMASTER_RULES,
      })
      return typeof dispose === 'function' ? dispose : () => {}
    } catch (error) {
      logger?.warn?.(`moss-skillmaster: rules section failed: ${error?.message ?? error}`)
      return () => {}
    }
  })
}
