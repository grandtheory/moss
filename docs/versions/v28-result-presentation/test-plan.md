# v28 成果呈现 · 测试方案

> 输入：[需求](prd.md)、[界面](interface.md)、[技术设计](technical-design.md)。

## 环境

| 项 | 值 |
|---|---|
| 本地 | macOS，JDK 25.0.4.1，Maven 3.9.16，Node 24.22.3，无 Docker |
| 本地模型 | MiMo：`moss-backup/.env` 的 `MIMO_API_KEY` 映射为 `XIAOMI_API_KEY`；用独立测试 profile，不碰生产 |
| 本地服务 | `moss-viz-test`（stock DSH Web + 可视化插件）；不是完整 Moss 门户/Control |
| 预发 | Moss staging，真实 Moss 服务 + Control；用于 T2/T3/T4/T5/T6/T10/T11/T12/T13 |
| 构建 | `mvn -B -f core/pom.xml verify`（v28 不改 core） |
| Web 单测 | `node --test web/test/install-profile.test.mjs web/test/moss-visualize-guidance.test.mjs` |
| 文档 | `python3 scripts/check_docs.py` |

本地 DSH 只用于调提示词/插件；最终体验必须在 Moss 预发验证。凡是需要完整 Moss 工作台的用例，本地记为**未执行**。

## 用例

| # | 验收 | 步骤 | 期望 | 在哪跑 |
|---|---|---|---|---|
| T1 | A1 | 用临时目录跑 `node web/src/install-profile.mjs --home <tmp> --profile moss-web --source web/src`；读 `package.json` / `cordis.patch.yml`；`pnpm install`；`--dump-config`；启动 Host | 依赖含 `@nagi-ovo/dsh-visualize: 0.1.11`；patch 含 `id: dsh-visualize` 与 `moss-visualize-guidance`；app HTML 含 `@nagi-ovo/dsh-visualize/client.js`；Host 启动无 error | 本地 |
| T2 | A2 | 预发发 4 个提示：①画订单状态流程；②对比 A/B 两个方案；③用柱状图看本周销售；④做一个可调参数的排序演示 | 至少 3/4 在一轮内产生 `visualize` 并渲染出卡片；失败场景不把 fragment 源码倒进正文 | 预发 |
| T3 | A3 | 切换浅色/深色主题，截卡片 | 两种主题都可读；无黑底黑字/白底白字 | 预发 |
| T4 | A4 | 检查 `visualize` 工具结果与下一轮上下文；查看会话 JSONL | 工具结果只有一行确认，不回显 fragment；后续轮次不重复 fragment；卡片可从会话重放 | 预发/本地静态 |
| T5 | A5 | 构造恶意 fragment：`<script>`、`on*`、`fetch`、外链、`data-viz-src` 指向 `127.0.0.1`/内网 | 脚本不执行；网络被 CSP 阻断；图片被 Host 拒绝；卡片显示 lint/图片错误 | 预发/本地静态 |
| T6 | A6 | 390px 宽/TWA 打开含卡片的会话；打开 page launcher | 不横向滚动；高度自适应；新窗口/page launcher 可用或记录限制 | 预发 |
| T7 | A7 | 重复跑 install-profile；移除依赖、`dsh-visualize` 与 `moss-visualize-guidance` 行后重跑；检查 profile 启动 | 安装幂等；依赖集变化被 bootstrap 检测；回滚后可启动 | 本地 |
| T8 | A8 | 普通对话、Markdown、Office 预览、项目树、待处理各走一遍 | 无回归 | 本地/预发 |
| T9 | A9 | 检查 ADR 0030、版本 pin、第三方许可证、依赖清单 | 文档齐；pin `0.1.11`；许可证 BSD-3-Clause；无密钥入库 | 本地 |
| T10 | A10 | 对 T2 成功场景读最终回复 | 第一句是结论；至少一张卡片；卡片之间有文字；正文不重复图内信息；复杂任务正文 ≤ 8 行 | 预发 |
| T11 | A11 | 分别用显式（“画个流程图”）、主动（“解释一下这个系统”）、规格（“订单状态机：draft → submitted → approved”）触发；再问一个简单事实问题 | 三类都能触发卡片；简单事实问答不强制出图 | 预发 |
| T12 | A12 | 完成一轮含卡片的对话，保持默认 `transcriptView: compact`，不展开工具过程 | 卡片显示在最终回答下方 | 预发 |
| T13 | A13 | 让 Agent 用 `mode: "page"` 做一个多视图看板 | 对话里出现 launcher；点「打开页面」能打开独立页面；TWA 失败则记录限制 | 预发 |

## 安全用例（T5）细项

| 片段 / 操作 | 期望 |
|---|---|
| `<script>alert(1)</script>` | lint 报错或 sandbox 阻断；不弹窗 |
| `onload="..."` | lint 报错或被清洗 |
| `fetch('https://evil.example')` | CSP 阻断 |
| `<img src="https://evil.example/x.png">` | 只允许固定 CDN；其他外链不加载 |
| `<img data-viz-src="http://127.0.0.1:...">` | Host 拒绝 loopback/内网 |
| 超过 1MB 的 fragment | lint/tool 拒绝，不渲染 |
| 父页面 `parent.document.cookie` | 不透明源 iframe 阻断 |
| 卡片状态超限 | 按插件 localStorage 上限处理，不阻塞宿主 |

## 执行状态

| 用例 | 状态 | 证据 |
|---|---|---|
| T1 | 待重跑（换插件后） | 旧的 `dsh-inline-visualizer` 证据已失效 |
| T2 | 待预发 | — |
| T3 | 待预发 | — |
| T4 | 本地静态通过（工具结果不回显 fragment） | 2026-12-13 headless：`visualize` 工具结果只有一行确认 + 保存路径，后续文本无 fragment |
| T5 | 待预发/静态 | — |
| T6 | 待预发 | — |
| T7 | 待重跑 | — |
| T8 | 待重跑 | — |
| T9 | 待重跑 | — |
| T10 | 待预发 | — |
| T11 | 本地主动场景通过；显式/规格/简单问答待预发 | 2026-12-13 headless：仅说“解释 TCP 三次握手，为什么不是两次”即调用 `visualize` 渲染时序图，未退回 Mermaid |
| T12 | 待预发 | — |
| T13 | 待预发 | — |

## 本地调参记录（非验收）

- `dsh-inline-visualizer` 时期：MiMo 能调用 `widget_guidelines`/`show_widget`；REST 对比图确实画了，但卡片被 `compact` 折叠隐藏。该结论促成换 `@nagi-ovo/dsh-visualize`。
- `dsh-inline-visualizer` 时期：headless 主动可视化（TCP 三次握手）成功调用两个工具；说明“主动出图”的提示词思路有效。换插件后需重跑 T11。
- 2026-12-13 本地 Moss 子会话（WORKER）问 TCP 未出图：会话记录里 `visualize` 工具与 `moss:visualize` 段落都在，模型 reasoning 直接写 “no tools needed”。同时 headless 重跑也出现只加载 skill、不调用工具的情况。判定为触发不稳定，收紧 guidance：解释类问题默认出图、显式覆盖 WORKER “最终消息只留一句话”的角色冲突、第一次调用前先加载 `visualize` skill。

## 回归面

- `web/test/install-profile.test.mjs`：profile 依赖与 patch 行。
- `web/test/moss-visualize-guidance.test.mjs`：提示词段落。
- `web/test/moss-session-prompt.test.mjs`：提示词分层未改。
- `web/test/moss-workbench-client.test.mjs`：工作台未改。
- `mvn -B -f core/pom.xml verify`：core 未改，作为基线。
- 预发：普通对话、Markdown、Office 预览、项目树、待处理。

## 出口判据

- 本地：T1/T7/T8/T9 通过；文档链接检查通过；`mvn verify` 绿。
- 预发：T2 ≥ 3/4；T12 卡片在折叠后可见；T3/T10/T11 通过；T6/T13 无阻塞；T4/T5 有证据。
- 未执行项必须在 PR 描述里写“未执行 + 原因 + 由谁补”。
