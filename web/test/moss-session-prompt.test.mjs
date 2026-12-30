import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import {
  apply, inject, name, PROMPT_TEXTS, taskIdFromSession,
} from '../src/moss-session-prompt.mjs'

// 旧工具名只用构造方式拼出，避免 T9 的旧名扫描把它们当成活引用。
const OLD_TOOL_NAMES = new RegExp(
  '\\b(' + [
    ['task', 'spawn'].join('_'),
    ['agent', 'spawn'].join('_'),
    ['list', 'my', 'agents'].join('_'),
    ['message', 'agent'].join('_'),
  ].join('|') + ')\\b')

function fakeContext({
  role,
  roleThrows = false,
  sectionThrows = false,
  orderThrows = false,
  base = 10200,
  getRole = true,
} = {}) {
  const sections = []
  const logs = []
  const services = new Map()
  const listeners = []
  const ctx = {
    logger: {
      warn: message => logs.push(message),
      debug: message => logs.push(message),
    },
    systemPrompt: {
      getSectionOrder(section) {
        if (orderThrows) throw new Error('order unavailable')
        return section === 'DEPLOYMENT_PERSONA_SUFFIX' ? base : 0
      },
      section(definition) {
        if (sectionThrows) throw new Error('section unavailable')
        sections.push(definition)
        return () => {}
      },
    },
    provide(service, value) {
      services.set(service, value)
    },
    get(service) {
      if (service === 'mossRole' && getRole) {
        return {
          roleOfSession() {
            if (roleThrows) throw new Error('role lookup failed')
            return role
          },
        }
      }
      return services.get(service)
    },
    on(event, handler, options) {
      listeners.push({ event, handler, options })
    },
    effect(factory) {
      return factory()
    },
  }
  return { ctx, sections, logs, services, listeners }
}

function applyWith(options) {
  const fake = fakeContext(options)
  apply(fake.ctx)
  return { ...fake, data: fake.services.get('mossPromptData') }
}

function section(fake, sectionName) {
  const found = fake.sections.find(entry => entry.name === sectionName)
  assert.ok(found, `${sectionName} registered`)
  return found
}

function render(fake, sectionName, session = {}) {
  const entry = section(fake, sectionName)
  return typeof entry.text === 'function' ? entry.text({ session }) : entry.text
}

const DEFAULT_PREFERENCES = Object.freeze({
  responseStyle: 'CONCISE',
  language: 'FOLLOW',
  formatting: 'MINIMAL',
  instructions: null,
  commonPrompt: null,
  mainPrompt: null,
  workerPrompt: null,
  subagentPrompt: null,
})

function preferences(patch = {}) {
  return { ...DEFAULT_PREFERENCES, ...patch }
}

test('registers as a Moss plugin with systemPrompt only', () => {
  assert.equal(name, 'moss-session-prompt')
  assert.deepEqual(inject, ['systemPrompt'])
})

test('registers five layers after the stock persona', () => {
  const fake = applyWith({ role: 'MAIN' })
  assert.deepEqual(fake.sections.map(entry => entry.name).sort(), [
    'moss:session-common',
    'moss:session-facts',
    'moss:session-personal',
    'moss:session-project',
    'moss:session-role',
  ])
  for (const entry of fake.sections) {
    assert.equal(entry.interpolate, false)
  }
  assert.equal(section(fake, 'moss:session-common').order, 10300)
  assert.equal(section(fake, 'moss:session-role').order, 10400)
  assert.equal(section(fake, 'moss:session-facts').order, 10410)
  assert.equal(section(fake, 'moss:session-project').order, 10420)
  assert.equal(section(fake, 'moss:session-personal').order, 10430)
})

test('falls back to the default persona order when placement is unavailable', () => {
  const fake = applyWith({ role: 'MAIN', orderThrows: true })
  assert.equal(section(fake, 'moss:session-common').order, 10300)
  assert.equal(section(fake, 'moss:session-role').order, 10400)
  assert.equal(section(fake, 'moss:session-facts').order, 10410)
  assert.equal(section(fake, 'moss:session-project').order, 10420)
  assert.equal(section(fake, 'moss:session-personal').order, 10430)
})

test('common layer carries language, answer contract, exceptions, and delivery rules', () => {
  const fake = applyWith({ role: 'MAIN' })
  const text = render(fake, 'moss:session-common')
  assert.match(text, /跟随用户最新一条消息的语言/)
  assert.match(text, /第一句就是结论/)
  assert.match(text, /简单问题 1–3 句/)
  assert.match(text, /复杂任务不超过 8 行/)
  assert.match(text, /最多 3 条依据/)
  assert.match(text, /例外（保留完整内容）/)
  assert.match(text, /报错或失败测试/)
  assert.match(text, /结束前自检/)
  assert.match(text, /文档默认图文/)
  assert.match(text, /files\/figs\/<name>\.svg/)
  assert.match(text, /未验证/)
  assert.match(text, /不要绕过授权/)
})

test('MAIN layer covers projects, delegation, and self-containment', () => {
  const fake = applyWith({ role: 'MAIN' })
  const text = render(fake, 'moss:session-role')
  assert.match(text, /你的角色：主会话（MAIN）/)
  assert.match(text, /task_get/)
  assert.match(text, /session_spawn/)
  assert.match(text, /subagent_spawn/)
  assert.match(text, /内容必须自包含/)
  assert.match(text, /先判断形态/)
  assert.match(text, /主会话直接处理，不建项目、不开会话/)
  assert.match(text, /合适的项目和会话/)
  assert.doesNotMatch(text, /项目与任务/)
  assert.doesNotMatch(text, /不值得建项目/)
  assert.match(text, /包括一次性小活/)
  assert.match(text, /可以出静态卡片/)
  assert.match(text, /会跨多轮或隔天继续/)
  assert.match(text, /需要项目目录沉淀结果/)
  assert.match(text, /不属于任何项目，也不满足第 4 条/)
  assert.match(text, /拿不准时先问/)

  const lines = text.split('\n')
  const routing = lines.slice(
    lines.indexOf('### 先判断形态') + 1,
    lines.indexOf('### 接续与生命周期')).filter(line => line.trim() !== '')
  assert.equal(routing.length, 5, 'MAIN routing must have five ordered steps')
  assert.match(routing[0], /^1\. 不执行新工作/)
  assert.match(routing[0], /项目已有结果/)
  assert.match(routing[0], /只在对话里，不产出项目文件/)
  assert.match(routing[0], /走第 2 条/)
  assert.doesNotMatch(routing[0], /一次性给出结论/)
  assert.match(routing[1], /^2\. .*session_continue/)
  assert.match(routing[1], /符合接续硬规则/)
  assert.match(routing[1], /不要用新会话绕过/)
  assert.match(routing[2], /^3\. .*session_spawn/)
  assert.match(routing[2], /调研、写作、改代码、跑数据/)
  assert.match(routing[2], /用户要求结果归到该项目/)
  assert.match(routing[2], /第 1 条的范围除外/)
  assert.doesNotMatch(routing[2], /subagent_spawn/)
  assert.match(routing[3], /^4\. .*task_create/)
  assert.match(routing[3], /确认卡片在工具调用期间弹出/)
  assert.match(routing[3], /用返回的 taskId 接着调 session_spawn/)
  assert.match(routing[4], /^5\. .*subagent_spawn/)
  assert.match(text, /session_detail/)
  assert.match(text, /session_dispatch/)
  assert.match(text, /attention_answer/)
  assert.match(text, /attention_decide/)
  assert.match(text, /subagent_stop/)
  assert.match(text, /DORMANT/)
  assert.match(text, /E_SESSION_ENDED/)
  assert.match(text, /action:"plan"/)
  assert.match(text, /action:"execute"/)
  assert.match(text, /不要调用 ask_user_question/)
  assert.match(text, /直接以说明结束本轮/)
  assert.match(text, /成功或失败本轮都继续，不结束本轮/)
  assert.match(text, /先调 task_create，用返回的 taskId 在同一轮接着调 session_spawn/)
  assert.match(text, /确认按这个方案执行吗？/)
  assert.match(text, /回复“确认”执行，或告诉我哪一项要改\/不执行。/)
  assert.match(text, /最多 8 项、最多并行 3 个/)
  assert.match(text, /用户明确确认后/)
  for (const copy of [
    '调度方案',
    '将执行 {N} 项：',
    '《{项目}》/《{会话}》—— {这一轮做什么}；交付：{交付物}',
    '《{项目}》/《{会话}》—— 关联：{理由}；这一轮：{做什么}',
    '确认按这个方案执行吗？',
    '回复“确认”执行，或告诉我哪一项要改/不执行。',
    '已取消，没有创建或发送任何内容。',
    '正在运行，已跳过',
    '已执行 {成功数} 项，失败 {失败数} 项：',
    '《{项目}》/《{会话}》失败：{原因}',
    '已发到《{项目}》的《{会话}》。关联：{理由}。不对就说“不是这个”。',
    '已停止《{会话}》的当前轮；排队里的消息可能仍会继续开始。',
    '已停止《{会话}》的当前轮，并清空了 {N} 条排队消息。',
    '《{会话}》当前没有运行中的轮次，也没有排队消息。',
    '已清空《{会话}》的 {N} 条排队消息；当前没有运行中的轮次。',
    '《{项目}》的《{会话}》在等你回答：{问题}',
    '已把你的回答发到《{项目}》的《{会话}》。',
    '要批准还是拒绝？',
    '已批准，会继续执行。',
    '已拒绝，不会执行。',
    '没有发出去，请重试。',
    '已继续《{项目}》的《{会话}》。',
    '《{会话}》已经结束，不能接续。要在这个项目新开一条吗？',
    '《{项目}》已归档，先恢复再发。',
  ]) {
    assert.ok(text.includes(copy), `MAIN prompt missing copy: ${copy}`)
  }
  assert.match(text, /skip\/queue/)
  assert.match(text, /clearQueue:true/)
  assert.match(text, /原生确认/)
  assert.match(text, /不得自行批准/)
  assert.match(text, /session_overview/)
  assert.match(text, /session_continue/)
  assert.match(text, /session_stop/)
  assert.match(text, /basis=EXPLICIT/)
  assert.match(text, /多候选/)
  assert.match(text, /2–3 个候选和理由/)
  assert.match(text, /只有主题相似/)
  assert.match(text, /记录误派/)
  assert.match(text, /排队还是等它跑完/)
  assert.match(text, /queued:true/)
  assert.match(text, /明确点名多条时按点名逐条发/)
  assert.match(text, /每条都要点明项目和理由/)
  assert.doesNotMatch(text, /接续回复/)
  assert.doesNotMatch(text, /result_submit/)
  assert.doesNotMatch(text, OLD_TOOL_NAMES)
  assert.doesNotMatch(text, /(使用|调用|通过)\s*(subagent(_fork)?|workflow)/)
})

test('MAIN and WORKER layers explain the automatic child-session report', () => {
  const main = render(applyWith({ role: 'MAIN' }), 'moss:session-role')
  assert.match(main, /【来自子会话 开头/)
  assert.match(main, /【来自子会话｜项目：…｜会话：…｜状态：…】/)
  assert.match(main, /系统自动回传的简报/)
  assert.match(main, /task_get \/ session_overview/)
  const worker = render(applyWith({ role: 'WORKER' }), 'moss:session-role')
  assert.match(worker, /被主会话派发或创建的这一轮完成或失败时/)
  assert.match(worker, /本轮最终回复作为摘要自动回传主会话并唤醒它/)
  assert.match(worker, /待决问题、建议下一步和产物通过 result_submit 提供/)
  assert.match(worker, /被用户或主会话停止时不回传/)
})

test('WORKER layer requires the result pack and hides project management', () => {
  const fake = applyWith({ role: 'WORKER' })
  const text = render(fake, 'moss:session-role')
  assert.match(text, /你的角色：项目会话（WORKER）/)
  assert.match(text, /【来自主会话 开头/)
  assert.match(text, /【来自主会话｜关联：…】/)
  assert.match(text, /不属于本会话：这条消息要处理的是 \{请求主题\}，我这边在做 \{当前主题\}。/)
  assert.match(text, /调用 result_submit/)
  assert.match(text, /不超过 100 字/)
  assert.match(text, /可以先出静态卡片/)
  assert.match(text, /后三者都是字符串数组/)
  assert.match(text, /缺少必要输入时直接问用户/)
  assert.match(text, /拆成若干边界清楚的并行子任务/)
  assert.match(text, /汇总并写进结果包/)
  assert.match(text, /每个子任务的 brief 必须自包含/)
  assert.match(text, /不能把整件事原样转给一个子代理/)
  assert.match(text, /subagent_stop/)
  assert.doesNotMatch(text, /(使用|调用|通过)\s*(subagent(_fork)?|workflow)/)
  assert.doesNotMatch(text, OLD_TOOL_NAMES)
  const taskMentions = text.split('\n')
    .filter(line => /task_(create|update)|session_spawn/.test(line))
  assert.equal(taskMentions.length, 0, 'tool-surface facts belong in the facts layer')
})

test('SUBAGENT layer has an output contract and no Moss management tools', () => {
  const fake = applyWith({ role: 'SUBAGENT' })
  const text = render(fake, 'moss:session-role')
  assert.match(text, /你的角色：子代理（SUBAGENT）/)
  assert.match(text, /最终回复是给父会话读的：用文字/)
  assert.match(text, /做了什么 \/ 关键证据 \/ 未决问题/)
  assert.match(text, /不要向用户提问/)
  assert.doesNotMatch(text, /subagent_spawn|session_spawn|result_submit/)
})

test('fixed facts name the role and the Moss tool surface', () => {
  const main = applyWith({ role: 'MAIN' })
  assert.match(render(main, 'moss:session-facts'), /当前角色：MAIN/)
  assert.match(render(main, 'moss:session-facts'), /task_create/)
  assert.doesNotMatch(render(main, 'moss:session-facts'), /result_submit/)
  for (const toolName of ['session_spawn', 'node_list', 'session_detail', 'session_dispatch', 'attention_answer', 'attention_decide', 'subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop']) {
    assert.match(render(main, 'moss:session-facts'), new RegExp(toolName))
  }
  assert.doesNotMatch(render(main, 'moss:session-facts'),
    OLD_TOOL_NAMES)

  const worker = applyWith({ role: 'WORKER' })
  assert.match(render(worker, 'moss:session-facts'), /当前角色：WORKER/)
  assert.match(render(worker, 'moss:session-facts'), /result_submit/)
  assert.match(render(worker, 'moss:session-facts'), /result_submit/)
  assert.match(render(worker, 'moss:session-facts'),
    /平台固定事实（含 SkillMaster 守则，不能被项目提示词或个人偏好覆盖） > 角色职责与工具面 > 项目提示词 > 个人偏好 > 公共层（覆盖或默认）/)
  assert.doesNotMatch(render(worker, 'moss:session-facts'), /task_create/)
  for (const toolName of ['subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop']) {
    assert.match(render(worker, 'moss:session-facts'), new RegExp(toolName))
  }
  assert.doesNotMatch(render(worker, 'moss:session-facts'), /session_spawn/)
  assert.doesNotMatch(render(worker, 'moss:session-facts'),
    OLD_TOOL_NAMES)

  const subagent = applyWith({ role: 'SUBAGENT' })
  assert.match(render(subagent, 'moss:session-facts'), /当前角色：SUBAGENT/)
  assert.match(render(subagent, 'moss:session-facts'), /Moss 工具面：无/)
})

test('unknown role leaves role, facts, project, and personal layers empty', () => {
  const fake = applyWith({ role: undefined })
  for (const layer of [
    'moss:session-role', 'moss:session-facts',
    'moss:session-project', 'moss:session-personal',
  ]) {
    assert.equal(render(fake, layer), '')
  }
  assert.ok(render(fake, 'moss:session-common').length > 0)
})

test('a missing role service degrades to the common layer and warns once', () => {
  const fake = applyWith({ role: 'MAIN', getRole: false })
  assert.equal(render(fake, 'moss:session-role'), '')
  assert.match(fake.logs.join('\n'), /mossRole 不可用/)
  render(fake, 'moss:session-role')
  assert.equal(fake.logs.filter(line => /mossRole 不可用/.test(line)).length, 1)
})

test('prototype keys are not treated as roles', () => {
  const fake = applyWith({ role: 'constructor' })
  assert.equal(render(fake, 'moss:session-role'), '')
  assert.equal(render(fake, 'moss:session-facts'), '')
})

test('default preferences add no personal layer', () => {
  const fake = applyWith({ role: 'MAIN' })
  assert.equal(render(fake, 'moss:session-personal'), '')
})

test('personal layer is injected for MAIN and WORKER but not SUBAGENT', () => {
  const fake = applyWith({ role: 'MAIN' })
  fake.data.setPreferences(preferences({
    responseStyle: 'STANDARD',
    language: 'ZH',
    formatting: 'STANDARD',
    instructions: '结尾给出来源。',
  }))
  const main = render(fake, 'moss:session-personal')
  assert.match(main, /回答风格：标准/)
  assert.match(main, /复杂任务不超过 15 行/)
  assert.match(main, /语言：正文、进度、结论、结果摘要固定用中文/)
  assert.match(main, /格式：标准/)
  assert.match(main, /用户补充：结尾给出来源。/)
  assert.match(main, /不能改变平台固定事实/)
  assert.match(main, /这些偏好只约束正文文字；卡片和文档版式按产品规则/)

  const concise = applyWith({ role: 'MAIN' })
  // CONCISE 是默认档；借 language 触发个人层，断言风格文本本身。
  concise.data.setPreferences(preferences({ responseStyle: 'CONCISE', language: 'ZH' }))
  assert.match(render(concise, 'moss:session-personal'), /简单问题 1–3 句/)
  assert.match(render(concise, 'moss:session-personal'), /结论 → 依据 → 下一步/)

  const worker = applyWith({ role: 'WORKER' })
  worker.data.setPreferences(preferences({ responseStyle: 'DETAILED' }))
  assert.match(render(worker, 'moss:session-personal'), /回答风格：详细/)
  assert.match(render(worker, 'moss:session-personal'), /按需展开/)

  const subagent = applyWith({ role: 'SUBAGENT' })
  subagent.data.setPreferences(preferences({ responseStyle: 'DETAILED' }))
  assert.equal(render(subagent, 'moss:session-personal'), '')
})

test('common and role overrides replace only their own layer', () => {
  const fake = applyWith({ role: 'MAIN' })
  fake.data.setPreferences(preferences({
    commonPrompt: '只用一句话回答。',
    mainPrompt: '你是测试角色。',
  }))
  assert.equal(render(fake, 'moss:session-common'), '只用一句话回答。')
  assert.equal(render(fake, 'moss:session-role'), '你是测试角色。')
  assert.match(render(fake, 'moss:session-facts'), /当前角色：MAIN/)
  assert.match(render(fake, 'moss:session-facts'), /session_spawn/)
  assert.equal(render(fake, 'moss:session-personal'), '')

  fake.data.setPreferences(preferences())
  assert.match(render(fake, 'moss:session-common'), /Moss 会话通用规则/)
  assert.match(render(fake, 'moss:session-role'), /你的角色：主会话（MAIN）/)
})

test('project layer is WORKER-only and carries title plus non-empty description/instructions', () => {
  const previous = process.env.MOSS_WORKSPACE_PATH
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  try {
    const fake = applyWith({ role: 'WORKER' })
    fake.data.setTask({
      taskId: 't_1',
      title: '官网改版',
      description: '提升转化，做到能列出 3 个改版点。',
      instructions: '先列来源，再给结论。',
    })
    const session = { id: 's_1', header: { cwd: '/workspace/tasks/t_1' } }
    const text = render(fake, 'moss:session-project', session)
    assert.match(text, /项目：官网改版/)
    assert.match(text, /描述：提升转化，做到能列出 3 个改版点。/)
    assert.match(text, /项目提示词：先列来源，再给结论。/)
    assert.doesNotMatch(text, /目标：/)
    assert.doesNotMatch(text, /验收：/)
    assert.doesNotMatch(text, /未填写/)
    assert.equal(render(fake, 'moss:session-project', {}), '')

    fake.data.setTask({ taskId: 't_1', title: '空项目', description: null, instructions: '' })
    const empty = render(fake, 'moss:session-project', session)
    assert.match(empty, /项目：空项目/)
    assert.doesNotMatch(empty, /描述：/)
    assert.doesNotMatch(empty, /项目提示词：/)
    assert.doesNotMatch(empty, /未填写/)
  } finally {
    if (previous === undefined) delete process.env.MOSS_WORKSPACE_PATH
    else process.env.MOSS_WORKSPACE_PATH = previous
  }
})

test('project layer is empty for MAIN/SUBAGENT and for unknown tasks', () => {
  const previous = process.env.MOSS_WORKSPACE_PATH
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  try {
    const session = { id: 's_1', header: { cwd: '/workspace/tasks/t_1' } }
    const main = applyWith({ role: 'MAIN' })
    main.data.setTask({ taskId: 't_1', title: 'x', description: null, instructions: 'y' })
    assert.equal(render(main, 'moss:session-project', session), '')

    const subagent = applyWith({ role: 'SUBAGENT' })
    subagent.data.setTask({ taskId: 't_1', title: 'x', description: null, instructions: 'y' })
    assert.equal(render(subagent, 'moss:session-project', session), '')

    const worker = applyWith({ role: 'WORKER' })
    assert.equal(render(worker, 'moss:session-project', session), '')
  } finally {
    if (previous === undefined) delete process.env.MOSS_WORKSPACE_PATH
    else process.env.MOSS_WORKSPACE_PATH = previous
  }
})

test('taskIdFromSession accepts tasks paths and rejects escapes', () => {
  const previous = process.env.MOSS_WORKSPACE_PATH
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  try {
    assert.equal(taskIdFromSession({ header: { cwd: '/workspace/tasks/t_1' } }), 't_1')
    assert.equal(taskIdFromSession({ header: { cwd: '/workspace/tasks/t_1/files' } }), 't_1')
    assert.equal(taskIdFromSession({ header: { cwd: '/workspace/other' } }), undefined)
    assert.equal(taskIdFromSession({ header: { cwd: '/elsewhere/tasks/t_1' } }), undefined)
    assert.equal(taskIdFromSession({ header: {} }), undefined)
  } finally {
    if (previous === undefined) delete process.env.MOSS_WORKSPACE_PATH
    else process.env.MOSS_WORKSPACE_PATH = previous
  }
})

test('refresh loads preferences and tasks from prompt-context', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  globalThis.fetch = async (url, options) => {
    assert.match(String(url), /\/moss\/web\/prompt-context$/)
    assert.equal(options.headers.Authorization, 'Bearer token')
    return {
      ok: true,
      json: async () => ({
        preferences: { responseStyle: 'DETAILED', instructions: '先给结论' },
        tasks: [{
          taskId: 't_1', title: '项目', description: '目标',
          instructions: '先列来源',
        }],
      }),
    }
  }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    assert.equal(fake.data.preferences().responseStyle, 'DETAILED')
    assert.equal(fake.data.preferences().instructions, '先给结论')
    assert.equal(fake.data.task('t_1').instructions, '先列来源')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('refresh failure keeps defaults and warns once', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let calls = 0
  globalThis.fetch = async () => {
    calls += 1
    return { ok: false, status: 503, json: async () => ({}) }
  }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    assert.equal(fake.data.preferences().responseStyle, 'CONCISE')
    assert.equal(fake.data.task('t_1'), undefined)
    assert.match(fake.logs.join('\n'), /prompt-context failed/)
    assert.equal(fake.logs.filter(line => /prompt-context failed/.test(line)).length, 1)
    const preStep = fake.listeners.find(entry => entry.event === 'agent/pre-step')
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    assert.equal(calls, 1, 'a failed refresh is not retried on the very next step')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('agent/created fills a missing worker task before the first step', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousWorkspace = process.env.MOSS_WORKSPACE_PATH
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  globalThis.fetch = async url => {
    const target = String(url)
    if (target.endsWith('/prompt-context')) {
      return {
        ok: true,
        json: async () => ({ preferences: {}, tasks: [] }),
      }
    }
    assert.match(target, /\/moss\/web\/tasks\/t_missing$/)
    return {
      ok: true,
      json: async () => ({
        taskId: 't_missing', title: '项目', description: null,
        instructions: '先列来源',
      }),
    }
  }
  try {
    const fake = applyWith({ role: 'WORKER' })
    await fake.data.whenLoaded()
    assert.equal(fake.data.task('t_missing'), undefined)

    const created = fake.listeners.find(entry => entry.event === 'agent/created')
    assert.ok(created, 'agent/created listener registered')
    await created.handler({
      agent: { session: { id: 's_1', header: { cwd: '/workspace/tasks/t_missing' } } },
    })

    assert.equal(fake.data.task('t_missing').instructions, '先列来源')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
    if (previousWorkspace === undefined) delete process.env.MOSS_WORKSPACE_PATH
    else process.env.MOSS_WORKSPACE_PATH = previousWorkspace
  }
})

test('agent/created resolves a seeded worker task from the session ledger', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousWorkspace = process.env.MOSS_WORKSPACE_PATH
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  process.env.MOSS_WORKSPACE_PATH = '/workspace'
  globalThis.fetch = async url => {
    const target = String(url)
    if (target.endsWith('/prompt-context')) {
      return { ok: true, json: async () => ({ preferences: {}, tasks: [] }) }
    }
    if (target.endsWith('/moss/web/session/s_seed/project')) {
      return { ok: true, json: async () => ({ sessionId: 's_seed', taskId: 't_seed' }) }
    }
    assert.match(target, /\/moss\/web\/tasks\/t_seed$/)
    return {
      ok: true,
      json: async () => ({
        taskId: 't_seed', title: '种子项目', description: '目标',
        instructions: '先列来源',
      }),
    }
  }
  try {
    const fake = applyWith({ role: 'WORKER' })
    await fake.data.whenLoaded()
    const session = { id: 's_seed', header: { cwd: '/workspace/seeded-branch' } }
    const created = fake.listeners.find(entry => entry.event === 'agent/created')
    await created.handler({ agent: { session } })

    assert.equal(fake.data.task('t_seed').instructions, '先列来源')
    assert.match(render(fake, 'moss:session-project', session), /项目提示词：先列来源/)
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
    if (previousWorkspace === undefined) delete process.env.MOSS_WORKSPACE_PATH
    else process.env.MOSS_WORKSPACE_PATH = previousWorkspace
  }
})

test('an in-flight refresh cannot overwrite a newer local save', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let release
  const pending = new Promise(resolve => { release = resolve })
  globalThis.fetch = () => pending
  try {
    const fake = applyWith({ role: 'MAIN' })
    fake.data.setPreferences(preferences({ responseStyle: 'DETAILED' }))
    release({
      ok: true,
      json: async () => ({ preferences: { responseStyle: 'CONCISE' }, tasks: [] }),
    })
    await fake.data.whenLoaded()
    assert.equal(fake.data.preferences().responseStyle, 'DETAILED')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('keeps an 8000-character override with newlines intact', () => {
  const fake = applyWith({ role: 'MAIN' })
  const text = `${'x'.repeat(7998)}\n\n`
  fake.data.setPreferences(preferences({ commonPrompt: text }))
  const rendered = render(fake, 'moss:session-common')
  assert.equal(rendered.length, 8000)
  assert.ok(rendered.endsWith('\n\n'))
})

test('invalid JSON keeps the cache and retries after the failure backoff', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let calls = 0
  globalThis.fetch = async () => {
    calls += 1
    return {
      ok: true,
      json: async () => { throw new SyntaxError('not json') },
    }
  }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    assert.equal(fake.data.preferences().responseStyle, 'CONCISE')
    assert.match(fake.logs.join('\n'), /prompt-context failed/)
    const preStep = fake.listeners.find(entry => entry.event === 'agent/pre-step')
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    assert.equal(calls, 1, 'a parse failure must not count as a successful refresh')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('a non-object prompt-context payload is treated as a failed refresh', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  globalThis.fetch = async () => ({ ok: true, json: async () => null })
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    assert.match(fake.logs.join('\n'), /payload must be an object/)
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('partial prompt-context responses do not clear the other half of the cache', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let response = { preferences: { responseStyle: 'DETAILED' } }
  globalThis.fetch = async () => ({ ok: true, json: async () => response })
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    fake.data.setTask({
      taskId: 't_1', title: '项目', description: null, instructions: '先列来源',
    })

    await fake.data.refresh()
    assert.equal(fake.data.preferences().responseStyle, 'DETAILED')
    assert.equal(fake.data.task('t_1').instructions, '先列来源')

    response = { tasks: [] }
    await fake.data.refresh()
    assert.equal(fake.data.preferences().responseStyle, 'DETAILED')
    assert.equal(fake.data.task('t_1'), undefined)
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('an invalid configured endpoint warns instead of silently using defaults', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://localhost:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let calls = 0
  globalThis.fetch = async () => { calls += 1 }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    assert.equal(calls, 0)
    assert.match(fake.logs.join('\n'), /control endpoint is invalid/)
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('an in-flight refresh cannot overwrite a newer local task', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let release
  const pending = new Promise(resolve => { release = resolve })
  globalThis.fetch = () => pending
  try {
    const fake = applyWith({ role: 'MAIN' })
    fake.data.setTask({
      taskId: 't_new', title: '新项目', description: null, instructions: '新说明',
    })
    release({
      ok: true,
      json: async () => ({ preferences: {}, tasks: [] }),
    })
    await fake.data.whenLoaded()
    assert.equal(fake.data.task('t_new').instructions, '新说明')
  } finally {
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('a failed refresh retries after the 15-second backoff', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  const previousNow = Date.now
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let now = 1_000_000
  Date.now = () => now
  let calls = 0
  globalThis.fetch = async () => {
    calls += 1
    return { ok: false, status: 503, json: async () => ({}) }
  }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    const preStep = fake.listeners.find(entry => entry.event === 'agent/pre-step')
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(calls, 1)

    now += 15_001
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(calls, 2)
  } finally {
    Date.now = previousNow
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('successful refresh waits for the 60-second window before the next one', async () => {
  const previousUrl = process.env.MOSS_WEB_CONTROL_URL
  const previousToken = process.env.MOSS_WEB_CONTROL_TOKEN
  const previousFetch = globalThis.fetch
  const previousNow = Date.now
  process.env.MOSS_WEB_CONTROL_URL = 'http://127.0.0.1:1234'
  process.env.MOSS_WEB_CONTROL_TOKEN = 'token'
  let now = 1_000_000
  Date.now = () => now
  let calls = 0
  globalThis.fetch = async () => {
    calls += 1
    return { ok: true, json: async () => ({ preferences: {}, tasks: [] }) }
  }
  try {
    const fake = applyWith({ role: 'MAIN' })
    await fake.data.whenLoaded()
    const preStep = fake.listeners.find(entry => entry.event === 'agent/pre-step')
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(calls, 1)

    now += 60_001
    preStep.handler({ agent: { session: { id: 's_1', header: {} } } }, () => undefined)
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(calls, 2)
  } finally {
    Date.now = previousNow
    globalThis.fetch = previousFetch
    if (previousUrl === undefined) delete process.env.MOSS_WEB_CONTROL_URL
    else process.env.MOSS_WEB_CONTROL_URL = previousUrl
    if (previousToken === undefined) delete process.env.MOSS_WEB_CONTROL_TOKEN
    else process.env.MOSS_WEB_CONTROL_TOKEN = previousToken
  }
})

test('exposes built-in layer texts for the advanced editor', () => {
  const fake = applyWith({ role: 'MAIN' })
  assert.deepEqual(fake.data.defaults(), PROMPT_TEXTS)
})

test('prompt texts stay byte-for-byte in sync with prompts.md', () => {
  const doc = readFileSync(
    new URL('../../docs/versions/v24-prompt-layers/prompts.md', import.meta.url),
    'utf8')
  const blocks = [...doc.matchAll(/```text\n([\s\S]*?)\n```/g)]
    .map(match => match[1])
  for (const [key, text] of Object.entries(PROMPT_TEXTS)) {
    const heading = text.split('\n')[0]
    const matches = blocks.filter(block => block.startsWith(heading))
    assert.equal(matches.length, 1, `${key} block count in prompts.md`)
    assert.equal(matches[0], text, `${key} block differs from prompts.md`)
  }
})

test('a failing role lookup does not escape the assembly', () => {
  const fake = applyWith({ role: 'MAIN', roleThrows: true })
  assert.equal(render(fake, 'moss:session-role'), '')
  assert.match(fake.logs.join('\n'), /role lookup failed/)
})

test('a failing section registration is logged and does not throw', () => {
  const fake = applyWith({ role: 'MAIN', sectionThrows: true })
  assert.equal(fake.sections.length, 0)
  assert.match(fake.logs.join('\n'), /section unavailable/)
})
