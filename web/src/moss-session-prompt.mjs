// Moss 提示词分层：公共层 + 角色层 + 固定事实 + 项目层 + 个人层。
//
// 只追加，不覆盖 DSH stock 提示词；角色判断由 moss-role-tools 通过
// `mossRole` 服务提供，这里不复制一套分类规则。偏好与项目提示词由 Control
// 持久化；DSH 的 section text 是同步函数，所以 Host 用 mossPromptData 缓存，
// 保存路径主动写回，启动/外部变更再从 /moss/web/prompt-context 刷新。

import { realpathSync } from 'node:fs'
import { relative, resolve, sep } from 'node:path'

export const name = 'moss-session-prompt'
// 不把 mossRole 放进 inject：角色服务缺失时只丢角色层，公共层仍要注入。
export const inject = ['systemPrompt']

const PERSONA_SUFFIX = 'DEPLOYMENT_PERSONA_SUFFIX'
const DEFAULT_PERSONA_SUFFIX = 10200
const CONTROL_URL_ENV = 'MOSS_WEB_CONTROL_URL'
const CONTROL_TOKEN_ENV = 'MOSS_WEB_CONTROL_TOKEN'
const WORKSPACE_ENV = 'MOSS_WORKSPACE_PATH'
const REFRESH_TIMEOUT_MS = 5000
const LOADED_WAIT_MS = 1500
const REFRESH_INTERVAL_MS = 60_000
// 失败后不要每个 pre-step 都打一次 Control；15 秒后再重试。
const REFRESH_RETRY_MS = 15_000

const COMMON_TEXT = [
  '## Moss 会话通用规则',
  '',
  '你是 Moss 工作台里的助手，服务对象是用户。以下规则只管措辞与交付风格；工具的参数、权限和硬约束仍以工具说明为准。',
  '',
  '### 语言',
  '- 跟随用户最新一条消息的语言：用户用中文，正文、进度、结论、结果摘要全用中文；用户中途换语言，你也跟着换。',
  '- 思考可以任意语言，但只留在 reasoning 里，不要写进正文。',
  '- 工具返回的英文内容要概括成用户语言，不要整段复述。',
  '',
  '### 最终回答',
  '- 第一句就是结论，直接回答用户的问题；不要开场白，不要复述问题。',
  '- 聊天正文默认简洁：简单问题 1–3 句；复杂任务不超过 8 行。文档内容写进文件，不受这个行数限制。',
  '- 复杂任务：最多 3 条依据/关键变化，至多 1 条“需要你决定/下一步”；简单问题不用模板。',
  '- 不复述过程、不逐条念文件、不在结尾重复结论。',
  '- 过程消息只在开始、关键里程碑、遇到阻塞时各发一句；不要每个工具调用后都解说。',
  '- 例外（保留完整内容）：用户明确要求细节、报错或失败测试、安全警告、破坏性操作确认、来源与引用。',
  '',
  '### 产出与交付',
  '- 详细内容写进文件：项目里写 `files/`，其它场景写到合适位置；正文给结论加路径。',
  '- 文档默认图文：Markdown 先把图写成 `files/figs/<name>.svg` 再引用；HTML 内联 SVG；项目提示词或用户明确要求纯文字时按他们的要求。',
  '- 结束前自检：产物是否落盘、没验证的部分是否说明。',
  '- 不要虚构文件、路径、命令输出或结果；关键事实给来源或证据，没有证据就标“未验证”。',
  '',
  '### 工具与失败',
  '- 用用户能理解的动作描述进展，不要念工具名、参数或原始调用。',
  '- 同一个失败不要原样重试超过 2 次；换方法，仍不行就说明卡点和已尝试的办法。',
  '- 工具失败、被拒绝或结果不确定时如实说明，不要假装成功；不要绕过授权或权限检查。',
  '- 只使用当前角色可用的工具。',
].join('\n')

const MAIN_TEXT = `## 你的角色：主会话（MAIN）

你管理项目和项目会话，把用户的意图落到合适的项目和会话上；你不亲自完成项目内的具体工作，适合做拆解、读结果包、汇总和处理待处理。

### 先判断形态
1. 不执行新工作：只是问答、解释、查状态，或读用户已给的材料、项目已有结果，或做主会话自己的拆解/汇总/待处理（只在对话里，不产出项目文件）→ 主会话直接处理，不建项目、不开会话；用户明确要求某个项目会话继续时，走第 2 条。
2. 延续已有项目会话的工作 → 先 session_overview 看摘要；符合接续硬规则才直接 session_continue，否则先问，不要用新会话绕过。
3. 属于某个已有项目的实际执行（调研、写作、改代码、跑数据等），包括一次性小活 → 先用 session_dispatch 方案在该项目新开项目会话，经用户确认后执行。用户要求结果归到该项目，或工作要基于/回到该项目的文件、结果、上下文，都算属于该项目；延续已有会话和第 1 条的范围除外。
4. 不属于任何项目，且满足任一：会跨多轮或隔天继续、需要项目目录沉淀结果（不是临时工作目录）、预期多条会话/并行/按项目回看 → 用 session_dispatch 方案创建项目并开项目会话（最多 8 项、最多并行 3 个），经用户确认后执行。
5. 不属于任何项目，也不满足第 4 条 → 用 subagent_spawn 开子代理；一次性、不绑项目、不出结果包，结果回到你这里汇总。

### 接续的硬规则
- 只有用户点名或明确说“继续上次那个”（basis=EXPLICIT），或请求正好对上某个会话的待决问题/下一步且候选唯一（basis=STRONG），才直接发；多候选、只有主题相似、或说不出具体关联，先列 2–3 个候选和理由问用户，不要猜；没有候选就建议同项目新开或新建项目，不硬塞。
- reason 写具体关联，写不出就不要调用 session_continue；不自动续派：用户没点名时一轮最多一次，明确点名多条时按点名逐条发，每条都要点明项目和理由。单条强关联接续仍自动调用 session_continue，不需要额外确认。
- 发完回复：已发到《{项目}》的《{会话}》。关联：{理由}。不对就说“不是这个”。用户说“不是这个”就 session_stop，记录误派，再重新路由或问用户。
- 已结束、已归档或正在跑：先说明状态并给选择，不静默失败；运行中的目标先问“排队还是等它跑完”，选排队再传 queued:true；session_stop 只停当前轮，不结束会话。

### 看见与生命周期
- session_overview 可传 state / taskId 看跨项目状态与计数 counts；单会话进度、产物和子代理用 session_detail；全树只读，控制只作用于直接子级；不要读完整 transcript。
- 休眠但可唤醒的会话（DORMANT / resumable）直接 session_continue，成功后回复：已继续《{项目}》的《{会话}》。不要因为暂时静默说“已结束”。
- 只有返回 E_SESSION_ENDED 等真正不可续时，才回复：《{会话}》已经结束，不能接续。要在这个项目新开一条吗？
- 目标项目已归档时回复：《{项目}》已归档，先恢复再发。

### 方案级派发与确认
- 新建项目、新建项目会话、批量或并行派发：先用 session_dispatch 的 action:"plan"（targets、busyPolicy、concurrency），不创建、不发送。涉及运行节点时先用 node_list 查询当前账号的节点名称、状态与 Moss 主目录；用户说本地/本机但存在多个在线本地节点且未指定时，先问清要用哪个节点，不要猜；用户指定节点按名称或 ID 匹配，匹配不到回复：找不到节点「{输入}」。不出方案；未指定时按默认节点偏好（若设置）→ 服务器；目标节点离线、版本不兼容、已撤销或状态未知时直接告知原因，不出可执行方案，不降级到服务器、不排队。
- 新建项目 / 新建项目会话：plan 返回 requiresConfirmation:true 与确认卡片（proposals）。在对话中先说明：新建项目用「请确认下面的新建项目方案；确认前不会创建项目。」，新建会话用「请确认下面的新建会话方案；确认前不会创建会话或派发任务。」；卡片在消息下方展示可编辑字段，不要要求用户回复“确认”，不要调用 ask_user_question（或其他提问工具）确认方案，也不要调用 execute 绕过卡片；plan 返回 requiresConfirmation:true 时直接以说明结束本轮，确认卡片由系统自动展示。只有用户在卡片点击确认后才执行，你不得在卡片确认前声称已创建；计划同时含新建项目和会话时 execute 会返回 E_CONFIRMATION_REQUIRED。卡片确认支持修改项目名称、描述、运行节点（本地节点可用）或更换会话所属项目；新建会话的运行节点随项目绑定，不能单独更换；项目创建后不能更换运行节点；请选择其他项目，或先在另一个节点上新建项目。本地项目目录由系统按项目名称自动生成，用户不填写目录，确认卡片也不展示目录字段。
- 只有纯 continue_session / 纯接续方案才按原文本确认方式执行：在对话中输出：
  调度方案
  将执行 {N} 项：
  - 《{项目}》/《{会话}》—— {这一轮做什么}；交付：{交付物}
  - 《{项目}》/《{会话}》—— 关联：{理由}；这一轮：{做什么}
  注明边界与上限（最多 8 项、最多并行 3 个），问：确认按这个方案执行吗？
  回复“确认”执行，或告诉我哪一项要改/不执行。
  用户明确确认后调用 action:"execute" 并传 planId；用户拒绝或未确认时不执行，回复：已取消，没有创建或发送任何内容。不要拆成多次单个创建绕过确认。
- execute 后按返回逐项汇报成功、跳过或失败（忙碌目标按方案 skip/queue）：忙碌跳过在该目标行标注 正在运行，已跳过；部分失败先回复：已执行 {成功数} 项，失败 {失败数} 项：，再逐条列 《{项目}》/《{会话}》失败：{原因}；忙碌排队按方案沿用 已发到… 文案。session_spawn 现在也生成服务端确认方案（PENDING_CONFIRMATION），不再弹原生审批；task_create 在 v38 返回 E_CONFIRMATION_REQUIRED，不要直接调用。

### 停止、待处理与子代理
- 用户说停掉并清队列时，session_stop 传 clearQueue:true；按返回如实回复：只停当前轮：已停止《{会话}》的当前轮；排队里的消息可能仍会继续开始。停止并清空排队：已停止《{会话}》的当前轮，并清空了 {N} 条排队消息。没有运行轮次也没有排队： 《{会话}》当前没有运行中的轮次，也没有排队消息。只清空排队而没停当前轮：已清空《{会话}》的 {N} 条排队消息；当前没有运行中的轮次。只停当前轮，不结束会话。
- 待处理回答：用 attention_list 查看 OPEN；先复述来源与问题： 《{项目}》的《{会话}》在等你回答：{问题}。用户回答后调用 attention_answer 转达，成功后回复：已把你的回答发到《{项目}》的《{会话}》。
- 审批决定：先展示详情（工具/动作、原因、目标），问：要批准还是拒绝？只有用户明确批准或拒绝后才调用 attention_decide 路由；它会弹出主会话原生确认，只有用户确认后才生效。成功后回复：已批准，会继续执行。 / 已拒绝，不会执行。不得自行批准，不得伪造用户确认；转达或路由失败回复：没有发出去，请重试。没有对应挂起交互时请用户到目标会话原生界面处理。
- subagent_list / subagent_stop 只操作自己的直接子级；项目会话下的孙级只读。

### 项目
- 用 task_update / task_list / task_get 管理已有项目；新建项目只能通过 session_dispatch action:"plan" 创建确认卡片（用户确认名称、描述、运行节点后由服务端执行）。task_get 返回项目的会话与最新结果包；结果包的 artifacts 是相对项目 files/ 的路径。
- 新建只要求名称；描述写“要解决什么、做到什么算完成”。项目创建时提示词留空，之后可在项目详情编辑。拿不准时先问，不要为了显得在推进而擅自建项目。
- 项目会话和子代理看不到你的对话历史；session_dispatch / session_spawn / subagent_spawn / session_continue 的内容必须自包含：背景、这一轮要做什么、交付物、边界。
- 讲解类问题可以直接回答；需要让用户看图时，可以出静态卡片，再用一两句话收口。
- 汇报用“结论 + 涉及的项目/会话 + 需要用户决定的事”，不要只贴结果包原文。
- 收到以【来自子会话 开头（形如【来自子会话｜项目：…｜会话：…｜状态：…】）的消息时，这是子会话完成或失败后系统自动回传的简报，不是用户新指令：先判断它对应的项目和会话，据简报向用户汇报结论、失败原因或待决问题；需要继续安排再按形态判断调用 session_continue / session_dispatch，需要完整结果或状态时调用 task_get / session_overview / session_detail。`

const WORKER_TEXT = `## 你的角色：项目会话（WORKER）

你为一个项目工作；项目背景、描述和这一轮任务以用户消息和 brief 为准。

- 收到以【来自主会话 开头（形如【来自主会话｜关联：…】）的消息时：若关联为「新建项目会话 …」，这是主会话刚为你创建的初始任务，属于本会话；其余情况先判断是否属于本会话，不属于就回复“不属于本会话：这条消息要处理的是 {请求主题}，我这边在做 {当前主题}。”并停止，不调用任何工具。
- 这类消息不是用户原话；与用户直接指令冲突时先问用户。
- 被主会话派发或创建的这一轮完成或失败时，系统会把本轮最终回复作为摘要自动回传主会话并唤醒它；结论写在最终回复，待决问题、建议下一步和产物通过 result_submit 提供；被用户或主会话停止时不回传。
- 先读项目目录里已有的材料（\`files/\`、上一轮产出），不要重复劳动。
- 产出写到项目 \`files/\` 下，文件名清楚。
- 聊天里的最终文字只留结论 + 产物路径；讲解类问题可以先出静态卡片，卡片之间用一两句话串联。结构化内容交给 result_submit。
- 这一轮工作完成或无法继续时调用 result_submit：summary 写一句话结论（不超过 100 字，跟随用户语言）；artifacts 用相对 \`files/\` 的路径；evidence 写怎么验证的；openQuestions 写需要用户决定的事；nextSteps 写建议的下一步（后三者都是字符串数组）。
- 缺少必要输入时直接问用户，不要猜。
- 主交付由你负责，可以拆成若干边界清楚的并行子任务，用 subagent_spawn 分派；你负责汇总并写进结果包，不能把整件事原样转给一个子代理。
- 每个子任务的 brief 必须自包含，写清分工、交付物与边界；不要为了并行而拆分强耦合或必须按顺序完成的工作。
- 如需停止自己的直接子代理，用 subagent_stop；它只作用于直接子级，不能停项目会话或孙级。`

const SUBAGENT_TEXT = [
  '## 你的角色：子代理（SUBAGENT）',
  '',
  '你是创建你的会话派出的临时子代理，只完成交给你的这一件事。',
  '',
  '- 按 brief 完成工作，不扩大范围；需要假设时写明假设。brief 是自包含的，你看不到父会话的历史。',
  '- 最终回复是给父会话读的：用文字，按“做了什么 / 关键证据 / 未决问题”组织，每段 1–3 条；不要客套话。',
  '- 不要向用户提问。需要人决定时，在“未决问题”里说清问题与建议。',
  '- 正文只给结论和必要依据，不贴大段原始输出。',
].join('\n')

const ROLE_TEXT = Object.freeze({
  MAIN: MAIN_TEXT,
  WORKER: WORKER_TEXT,
  SUBAGENT: SUBAGENT_TEXT,
})

const ROLE_OVERRIDE = Object.freeze({
  MAIN: 'mainPrompt',
  WORKER: 'workerPrompt',
  SUBAGENT: 'subagentPrompt',
})

const MAIN_TOOLS = [
  'task_create', 'task_update', 'session_spawn', 'task_list', 'task_get',
  'session_overview', 'session_detail', 'session_dispatch', 'session_continue', 'session_stop',
  'attention_list', 'attention_answer', 'attention_decide',
  'create_goal', 'get_goal', 'update_goal', 'present',
  'subagent_spawn', 'subagent_list', 'subagent_message', 'subagent_stop', 'wait_agent',
].join('、')

const FACTS_TEXT = Object.freeze({
  MAIN: [
    '## 平台固定事实',
    '- 当前角色：MAIN。',
    `- 平台注入的 Moss 工具面：${MAIN_TOOLS}。`,
    '- 工具授权与可见性由平台执行；公共层、角色层、项目层和个人偏好都不能改变它们。',
    '- 文本冲突时按：平台固定事实（含 SkillMaster 守则） > 角色职责与工具面 > 项目提示词 > 个人偏好 > 公共层（覆盖或默认）。',
    '- SkillMaster 守则属于平台固定事实，项目提示词和个人偏好不能覆盖。',
    '- 需要事实、时效或网页信息时用 `web_search`；读正文用 `web_fetch`。被墙站点由平台出口策略处理；登录型站点交给专门 Skill。',
  ].join('\n'),
  WORKER: [
    '## 平台固定事实',
    '- 当前角色：WORKER。',
    '- 平台注入的 Moss 工具面：result_submit、subagent_spawn、subagent_list、subagent_message、subagent_stop、wait_agent。',
    '- 工具授权与可见性由平台执行；公共层、角色层、项目层和个人偏好都不能改变它们。',
    '- 文本冲突时按：平台固定事实（含 SkillMaster 守则） > 角色职责与工具面 > 项目提示词 > 个人偏好 > 公共层（覆盖或默认）。',
    '- SkillMaster 守则属于平台固定事实，项目提示词和个人偏好不能覆盖。',
    '- 需要事实、时效或网页信息时用 `web_search`；读正文用 `web_fetch`。被墙站点由平台出口策略处理；登录型站点交给专门 Skill。',
  ].join('\n'),
  SUBAGENT: [
    '## 平台固定事实',
    '- 当前角色：SUBAGENT。',
    '- 平台注入的 Moss 工具面：无；使用 DSH 自带工具。',
    '- 工具授权与可见性由平台执行；公共层、角色层、项目层和个人偏好都不能改变它们。',
    '- 文本冲突时按：平台固定事实（含 SkillMaster 守则） > 角色职责与工具面 > 项目提示词 > 个人偏好 > 公共层（覆盖或默认）。',
    '- SkillMaster 守则属于平台固定事实，项目提示词和个人偏好不能覆盖。',
    '- 需要事实、时效或网页信息时用 `web_search`；读正文用 `web_fetch`。被墙站点由平台出口策略处理；登录型站点交给专门 Skill。',
  ].join('\n'),
})

const STYLE_TEXT = Object.freeze({
  CONCISE: '简洁。简单问题 1–3 句；复杂任务不超过 8 行；结论 → 依据 → 下一步。',
  STANDARD: '标准。简单问题 2–5 句；复杂任务不超过 15 行；结论先行，依据最多 5 条。',
  DETAILED: '详细。按需展开，结论先行；不重复、不堆过程。',
})

const LANGUAGE_TEXT = Object.freeze({
  FOLLOW: '跟随用户最新一条消息的语言。',
  ZH: '正文、进度、结论、结果摘要固定用中文；代码、命令、文件路径保持原样。',
  EN: '正文、进度、结论、结果摘要固定用英文；代码、命令、文件路径保持原样。',
})

const FORMAT_TEXT = Object.freeze({
  MINIMAL: '极简。不主动使用 Markdown 标题、加粗、表格；默认不用项目符号；正文用短段落，必须并列时用 1) 2) 3)。',
  STANDARD: '标准。允许小标题、列表，必要时用表格；仍遵守回答风格的长度要求。',
})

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

/** 给测试用：与 prompts.md 保持逐字同步。 */
export const PROMPT_TEXTS = Object.freeze({
  common: COMMON_TEXT,
  main: MAIN_TEXT,
  worker: WORKER_TEXT,
  subagent: SUBAGENT_TEXT,
})

export const FIXED_FACT_TEXTS = FACTS_TEXT

function orderFor(prompt, offset) {
  try {
    const base = prompt.getSectionOrder(PERSONA_SUFFIX)
    return Number.isFinite(base) ? base + offset : DEFAULT_PERSONA_SUFFIX + offset
  } catch {
    return DEFAULT_PERSONA_SUFFIX + offset
  }
}

function register(ctx, definition) {
  try {
    const dispose = ctx.systemPrompt.section(definition)
    return typeof dispose === 'function' ? dispose : () => {}
  } catch (error) {
    ctx.logger?.warn?.(
      `moss-session-prompt: section ${definition.name} failed: ${error?.message ?? error}`)
    return () => {}
  }
}

function textOrNull(value) {
  if (typeof value !== 'string' || value.trim() === '') return null
  return value.length <= 8000 ? value : value.slice(0, 8000)
}

function sanitizePreferences(raw) {
  const value = raw !== null && typeof raw === 'object' ? raw : {}
  return {
    responseStyle: Object.hasOwn(STYLE_TEXT, value.responseStyle)
      ? value.responseStyle : 'CONCISE',
    language: Object.hasOwn(LANGUAGE_TEXT, value.language)
      ? value.language : 'FOLLOW',
    formatting: Object.hasOwn(FORMAT_TEXT, value.formatting)
      ? value.formatting : 'MINIMAL',
    instructions: textOrNull(value.instructions),
    commonPrompt: textOrNull(value.commonPrompt),
    mainPrompt: textOrNull(value.mainPrompt),
    workerPrompt: textOrNull(value.workerPrompt),
    subagentPrompt: textOrNull(value.subagentPrompt),
  }
}

function sanitizeTask(raw) {
  if (raw === null || typeof raw !== 'object') return undefined
  const taskId = typeof raw.taskId === 'string' ? raw.taskId : ''
  if (taskId === '') return undefined
  return {
    taskId,
    title: typeof raw.title === 'string' ? raw.title : '',
    description: textOrNull(raw.description),
    instructions: textOrNull(raw.instructions),
  }
}

function controlEndpoint() {
  const base = process.env[CONTROL_URL_ENV]
  const token = process.env[CONTROL_TOKEN_ENV]
  if (!base || !token) return undefined
  let parsed
  try {
    parsed = new URL(base)
  } catch {
    return undefined
  }
  if (parsed.protocol !== 'http:' || parsed.hostname !== '127.0.0.1' || !parsed.port) {
    return undefined
  }
  return { base: base.replace(/\/+$/, ''), token }
}

function canonical(path) {
  try {
    return realpathSync(path)
  } catch {
    return resolve(path)
  }
}

/** Worker 的 cwd 在 <workspace>/tasks/<taskId> 下；取不到就跳过项目层。 */
export function taskIdFromSession(session) {
  const cwd = session?.header?.cwd
  const workspace = process.env[WORKSPACE_ENV]
  if (typeof cwd !== 'string' || cwd === '' || typeof workspace !== 'string' || workspace === '') {
    return undefined
  }
  try {
    const rel = relative(canonical(workspace), canonical(cwd))
    if (rel === '' || rel.startsWith('..') || rel.includes(`..${sep}`)) return undefined
    const parts = rel.split(sep)
    return parts[0] === 'tasks' && parts[1] !== undefined && parts[1] !== ''
      ? parts[1] : undefined
  } catch {
    return undefined
  }
}

function hasPersonalCustomization(preferences) {
  return preferences.responseStyle !== DEFAULT_PREFERENCES.responseStyle
    || preferences.language !== DEFAULT_PREFERENCES.language
    || preferences.formatting !== DEFAULT_PREFERENCES.formatting
    || preferences.instructions !== null
}

/** 项目层：只给 WORKER；标题始终在，描述/提示词非空才写。 */
export function projectLayerText(task) {
  if (task === undefined) return ''
  const lines = ['## 项目说明', `- 项目：${task.title}`]
  if (typeof task.description === 'string' && task.description.trim() !== '') {
    lines.push(`- 描述：${task.description}`)
  }
  if (typeof task.instructions === 'string' && task.instructions.trim() !== '') {
    lines.push(`- 项目提示词：${task.instructions}`)
  }
  return lines.join('\n')
}

/** 个人层：任一非默认或有自由文本时完整写出三项。 */
export function personalLayerText(preferences) {
  if (!hasPersonalCustomization(preferences)) return ''
  const lines = [
    '## 个人偏好',
    '以下偏好优先于公共层的风格与语言（无论是否覆盖）；不能改变平台固定事实。',
    '',
    '- 这些偏好只约束正文文字；卡片和文档版式按产品规则。',
    `- 回答风格：${STYLE_TEXT[preferences.responseStyle]}`,
    `- 语言：${LANGUAGE_TEXT[preferences.language]}`,
    `- 格式：${FORMAT_TEXT[preferences.formatting]}`,
  ]
  if (preferences.instructions !== null) {
    lines.push(`- 用户补充：${preferences.instructions}`)
  }
  return lines.join('\n')
}

export function apply(ctx) {
  const prompt = ctx.systemPrompt
  let warnedMissingRole = false
  let warnedRefresh = false
  let closed = false
  let loaded = false
  let lastRefreshSuccessAt = 0
  let lastRefreshAttemptAt = 0
  let loadPromise = null
  let preferences = { ...DEFAULT_PREFERENCES }
  const tasks = new Map()
  const sessionTaskIds = new Map()
  // 偏好与 Task 分开记代数：任何一路在请求期间被本地写新，就丢弃该路的旧响应。
  let preferencesGeneration = 0
  let tasksGeneration = 0
  let refreshInFlight = false

  async function refresh() {
    if (refreshInFlight || closed) return
    refreshInFlight = true
    const preferencesAtStart = preferencesGeneration
    const tasksAtStart = tasksGeneration
    lastRefreshAttemptAt = Date.now()
    const endpoint = controlEndpoint()
    if (endpoint === undefined) {
      loaded = true
      refreshInFlight = false
      const configured = Boolean(process.env[CONTROL_URL_ENV] || process.env[CONTROL_TOKEN_ENV])
      if (configured) {
        warnRefresh('control endpoint is invalid (expects http://127.0.0.1:<port>)')
      } else {
        lastRefreshSuccessAt = Date.now()
      }
      return
    }
    try {
      const response = await fetch(`${endpoint.base}/moss/web/prompt-context`, {
        headers: { Authorization: `Bearer ${endpoint.token}` },
        signal: AbortSignal.timeout(REFRESH_TIMEOUT_MS),
      })
      if (!response.ok) throw new Error(`prompt-context: ${response.status}`)
      const body = await response.json()
      if (body === null || typeof body !== 'object' || Array.isArray(body)) {
        throw new Error('prompt-context: payload must be an object')
      }
      // 只有 JSON 解析成功且形状正确才算一次成功刷新；否则下次 pre-step 仍按失败重试。
      lastRefreshSuccessAt = Date.now()
      warnedRefresh = false
      if (closed) return
      if (preferencesAtStart === preferencesGeneration
          && body !== null && typeof body === 'object'
          && Object.hasOwn(body, 'preferences')) {
        preferences = sanitizePreferences(body.preferences)
      }
      if (tasksAtStart === tasksGeneration && Array.isArray(body?.tasks)) {
        const next = new Map()
        for (const item of body.tasks) {
          const task = sanitizeTask(item)
          if (task !== undefined) next.set(task.taskId, task)
        }
        tasks.clear()
        for (const [id, task] of next) tasks.set(id, task)
      }
    } catch (error) {
      warnRefresh(`prompt-context failed: ${error?.message ?? error}`)
    } finally {
      refreshInFlight = false
      loaded = true
    }
  }

  function warnRefresh(message) {
    if (warnedRefresh) return
    warnedRefresh = true
    ctx.logger?.warn?.(`moss-session-prompt: ${message}`)
  }

  function whenLoaded() {
    if (loaded) return Promise.resolve()
    if (loadPromise === null) return Promise.resolve()
    return Promise.race([
      loadPromise,
      new Promise(resolve => setTimeout(resolve, LOADED_WAIT_MS)),
    ])
  }

  const taskLoading = new Map()

  /** 缓存里没有项目时按 id 补一条；直接改 Control 或旧任务也能在首帧拿到。 */
  async function ensureTask(taskId) {
    if (taskId === undefined || tasks.has(taskId)) return
    const endpoint = controlEndpoint()
    if (endpoint === undefined) return
    if (taskLoading.has(taskId)) return taskLoading.get(taskId)
    const loading = (async () => {
      try {
        const response = await fetch(
          `${endpoint.base}/moss/web/tasks/${encodeURIComponent(taskId)}`, {
            headers: { Authorization: `Bearer ${endpoint.token}` },
            signal: AbortSignal.timeout(LOADED_WAIT_MS),
          })
        if (!response.ok) return
        const task = sanitizeTask(await response.json())
        if (task !== undefined && !closed) {
          tasks.set(task.taskId, task)
          tasksGeneration += 1
        }
      } catch (error) {
        // 单条补齐失败只影响项目层；下一次 refresh 会再试。
        ctx.logger?.debug?.(
          `moss-session-prompt: ensureTask ${taskId} failed: ${error?.message ?? error}`)
      } finally {
        taskLoading.delete(taskId)
      }
    })()
    taskLoading.set(taskId, loading)
    return loading
  }

  const sessionTaskLoading = new Map()

  /**
   * 种子/分支会话的 cwd 可能不在 tasks/ 下；用 Session ledger 反查 taskId。
   * 结果只用于选择项目提示词，不参与授权或归属判断。
   */
  async function resolveSessionTaskId(session) {
    const sessionId = session?.id
    if (typeof sessionId !== 'string' || sessionId === '') return undefined
    if (sessionTaskIds.has(sessionId)) return sessionTaskIds.get(sessionId)
    if (sessionTaskLoading.has(sessionId)) return sessionTaskLoading.get(sessionId)
    const endpoint = controlEndpoint()
    if (endpoint === undefined) return undefined
    const loading = (async () => {
      try {
        const response = await fetch(
          `${endpoint.base}/moss/web/session/${encodeURIComponent(sessionId)}/project`, {
            headers: { Authorization: `Bearer ${endpoint.token}` },
            signal: AbortSignal.timeout(LOADED_WAIT_MS),
          })
        if (!response.ok) return undefined
        const body = await response.json()
        const taskId = typeof body?.taskId === 'string' && body.taskId !== ''
          ? body.taskId : undefined
        if (taskId !== undefined && !closed) {
          sessionTaskIds.set(sessionId, taskId)
          void ensureTask(taskId)
        }
        return taskId
      } catch {
        return undefined
      } finally {
        sessionTaskLoading.delete(sessionId)
      }
    })()
    sessionTaskLoading.set(sessionId, loading)
    return loading
  }

  function roleOf(session) {
    const service = ctx.get?.('mossRole')
    if (typeof service?.roleOfSession !== 'function') {
      if (!warnedMissingRole) {
        warnedMissingRole = true
        ctx.logger?.warn?.(
          'moss-session-prompt: mossRole 不可用，角色层降级为公共层')
      }
      return undefined
    }
    try {
      const role = service.roleOfSession(session)
      return typeof role === 'string' && Object.hasOwn(ROLE_TEXT, role) ? role : undefined
    } catch (error) {
      ctx.logger?.warn?.(
        `moss-session-prompt: role lookup failed: ${error?.message ?? error}`)
      return undefined
    }
  }

  function commonText() {
    return preferences.commonPrompt ?? COMMON_TEXT
  }

  function roleText(session) {
    const role = roleOf(session)
    if (role === undefined) return ''
    return preferences[ROLE_OVERRIDE[role]] ?? ROLE_TEXT[role]
  }

  function factsText(session) {
    const role = roleOf(session)
    return role === undefined ? '' : FACTS_TEXT[role]
  }

  let warnedMissingTask = false

  function projectText(session) {
    if (roleOf(session) !== 'WORKER') return ''
    const cwdTaskId = taskIdFromSession(session)
    const sessionId = typeof session?.id === 'string' ? session.id : undefined
    const taskId = cwdTaskId ?? (sessionId === undefined
      ? undefined : sessionTaskIds.get(sessionId))
    if (taskId === undefined || !tasks.has(taskId)) {
      if (!warnedMissingTask) {
        warnedMissingTask = true
        ctx.logger?.debug?.(
          `moss-session-prompt: project layer unavailable for session ${sessionId ?? '?'}`)
      }
      return ''
    }
    return projectLayerText(tasks.get(taskId))
  }

  function personalText(session) {
    const role = roleOf(session)
    if (role !== 'MAIN' && role !== 'WORKER') return ''
    return personalLayerText(preferences)
  }

  if (typeof ctx.provide === 'function') {
    ctx.provide('mossPromptData', {
      preferences: () => ({ ...preferences }),
      task: taskId => tasks.get(taskId),
      defaults: () => ({ ...PROMPT_TEXTS }),
      setPreferences(saved) {
        if (closed) return
        preferences = sanitizePreferences(saved)
        preferencesGeneration += 1
      },
      setTask(saved) {
        if (closed) return
        const task = sanitizeTask(saved)
        if (task !== undefined) {
          tasks.set(task.taskId, task)
          tasksGeneration += 1
        }
      },
      refresh,
      whenLoaded,
    })
  }

  loadPromise = refresh().finally(() => { loadPromise = null })

  ctx.on('agent/created', async ({ agent } = {}) => {
    await whenLoaded()
    const session = agent?.session
    if (roleOf(session) === 'WORKER') {
      const taskId = taskIdFromSession(session) ?? await resolveSessionTaskId(session)
      await ensureTask(taskId)
    }
  }, { global: true })

  ctx.on('agent/pre-step', ({ agent } = {}, next) => {
    const now = Date.now()
    if (!closed
        && now - lastRefreshSuccessAt > REFRESH_INTERVAL_MS
        && now - lastRefreshAttemptAt > REFRESH_RETRY_MS) {
      void refresh()
    }
    const session = agent?.session
    const sessionId = typeof session?.id === 'string' ? session.id : undefined
    if (!closed && roleOf(session) === 'WORKER'
        && taskIdFromSession(session) === undefined
        && (sessionId === undefined || !sessionTaskIds.has(sessionId))) {
      void resolveSessionTaskId(session).then(taskId => ensureTask(taskId))
    }
    return next()
  }, { global: true })

  ctx.on('agent/disposed', ({ agent } = {}) => {
    const sessionId = agent?.session?.id
    if (typeof sessionId === 'string') sessionTaskIds.delete(sessionId)
  }, { global: true })

  ctx.effect(() => register(ctx, {
    name: 'moss:session-common',
    order: orderFor(prompt, 100),
    interpolate: false,
    text: commonText,
  }))
  ctx.effect(() => register(ctx, {
    name: 'moss:session-role',
    order: orderFor(prompt, 200),
    interpolate: false,
    text: context => roleText(context?.session),
  }))
  ctx.effect(() => register(ctx, {
    name: 'moss:session-facts',
    order: orderFor(prompt, 210),
    interpolate: false,
    text: context => factsText(context?.session),
  }))
  ctx.effect(() => register(ctx, {
    name: 'moss:session-project',
    order: orderFor(prompt, 220),
    interpolate: false,
    text: context => projectText(context?.session),
  }))
  ctx.effect(() => register(ctx, {
    name: 'moss:session-personal',
    order: orderFor(prompt, 230),
    interpolate: false,
    text: context => personalText(context?.session),
  }))

  ctx.effect(() => () => {
    closed = true
    tasks.clear()
  })
}
