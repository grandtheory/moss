# v28 成果呈现 · 技术设计

> 输入：[需求](prd.md)、[界面](interface.md)。决策记录：[ADR 0030](../../decisions/0030-inline-visualizer.md)。

## 1. 架构

### 1.1 组件与边界

```text
Moss Web（浏览器）
  └─ DSH Web Client
       └─ @nagi-ovo/dsh-visualize / client.js
            ├─ VisualizeCard / TurnCards：inline · wide · page launcher
            ├─ 折叠回合：卡片再显示在最终回答下方
            └─ 不透明源 sandbox iframe + CSP
                 └─ data-viz-src 图片走 Host 图片路由

Moss Host（DSH Web Host）
  └─ @nagi-ovo/dsh-visualize / lib/index.js
       ├─ tool: visualize(action, fragment, title, mode, summary, path, old_str, new_str)
       ├─ 卡片存储：$DSH_HOME/visualize/sessions/<session>/
       ├─ fragment lint gate + self-repair
       └─ 图片嵌入：工作区文件 / 公网图片，SSRF 防护与大小限制
  └─ moss-visualize-skill
       └─ rank 250 的 visualize skill（覆盖插件 bundled rank 600）
  └─ moss-visualize-guidance
       └─ 系统提示词段落 moss:visualize（非 SUBAGENT 会话）
```

- **不新增 core 端口、不新增 Control API、不新增数据库表**。
- 插件是 `moss-web` profile 的一个依赖；Host 半部注册工具、skill 与卡片存储，Client 半部注册卡片视图。
- 卡片 fragment 不写进用户 workspace；存在 `$DSH_HOME/visualize/sessions/` 下，按会话隔离。

### 1.2 数据流

```text
1. 角色提示词判断这个角色能不能用卡片；guidance 判断这一问值不值得出图；模型加载 Moss 版 visualize skill 拿 fragment 契约
2. 调 visualize({
     fragment: "内联 HTML/SVG",
     title, mode: "inline" | "wide" | "page",
     summary?（page 建议给）, action: "create"
   })
3. Host lint fragment；把卡片写入 per-session store；
   工具结果只返回一行确认、warnings 与 imageReport
4. Client 渲染卡片；模型生成参数时就开始渲染
5. 回合完成后，DSH 折叠工具过程时，卡片会再显示在最终回答下方
6. 修正已渲染卡片：visualize({ action: "update", path, title, old_str, new_str })
```

关键约束：

- `fragment` 只写内联 HTML/SVG，不带 `<!doctype>`、`<html>`、`<head>`、`<body>`。
- 静态资源只允许固定 CDN；`fetch` / XHR / WebSocket / 表单提交被 CSP 阻断。
- 图片用 `<img data-viz-src="...">`，由 Host 嵌入；不允许客户端直接读工作区或私网。
- 工具结果不回显 fragment，避免把同一段 markup 在上下文里写两遍。

### 1.3 装配点

| 文件 | 改动 | 作用 |
|---|---|---|
| `web/src/install-profile.mjs` | `dependencies` 增加 `@nagi-ovo/dsh-visualize: 0.1.11`，插件列表增加 `moss-visualize-guidance` 与 `moss-visualize-skill` | 让 profile 的 `pnpm install` 拉到插件，并复制 Moss 提示词与 skill 插件 |
| `web/src/cordis.patch.yml` | `insert` 增加 `moss-visualize-guidance`、`moss-visualize-skill` 与 `dsh-visualize` 行 | 让 Host 组合挂载提示词、skill provider 与可视化插件 |
| `web/src/moss-visualize-guidance.mjs` | 新增 | 只对非 SUBAGENT 会话注入“什么时候值得出图、怎么摆”的系统提示词段落 |
| `web/src/moss-visualize-skill/` | 新增 | rank 250 的 `visualize` skill provider；静态优先、去掉 Mermaid 回退、不强制读设计文档 |
| `web/src/moss-tool-guard.mjs` | 新增 `visualize` 分支 | 卡片 `path` 属于 DSH_HOME，不按工作区路径送到 Tool Guard |
| `core/harness/src/main/resources/tool-catalog.json`、`ToolCatalogBaselineTest.java` | 增加 `visualize` | Tool Guard 开启时工具不被判 `E_TOOL_UNKNOWN` |
| `core/portal/src/main/resources/application.yml`、`.github/workflows/{online,staging}-deploy.yml` | 默认允许集增加 `visualize` | Tool Guard 开启时工具不被判 `E_TOOL_NOT_GRANTED` |
| `docs/versions/v28-result-presentation/*` | 新增 | 交付文档 |
| `docs/decisions/0030-inline-visualizer.md` | 新增 | 决策记录 |

> 2026-12-13 hotfix：生产 DSH 为 0.2.3-alpha.3。profile 的 `dsh-llm-pi-ai` 升到同版本，`pnpm-workspace.yaml` 的 `overrides` 把 visualize 的 peer 包钉在 alpha.3，并开启 `autoInstallPeers`；否则 `@nagi-ovo/dsh-visualize` 因缺 `@deepseek-ai/dsh-tools` 无法 import。overrides 不能放 `package.json#pnpm`：pnpm 11+ 会忽略它。

`install-profile.mjs` 把 `web/src/cordis.patch.yml` 原样复制到 `$DSH_HOME/profiles/<profile>/cordis.patch.yml`；`@nagi-ovo/dsh-visualize` 由 pnpm 装进 profile 的 `node_modules`。

### 1.4 与提示词的关系

- `web/src/moss-session-prompt.mjs` 本版同步调整：
  - 公共层把“简洁/8 行”限定为聊天正文，文档文件不受限；并写入文档默认图文约定（Markdown 用 `files/figs/*.svg`，HTML 内联 SVG）。
  - MAIN 层写明讲解类问题可以出静态卡片；WORKER 层把“最终消息一句话”改成“最终**文字**一句话 + 可以出卡”，并写明交付用 `result_submit`；SUBAGENT 层只保留给父会话写文字的规则。`moss-role-tools` 同时把 `visualize` 从 SUBAGENT 工具面移除，卡片权限由工具面决定，不再靠提示词说“不要出卡片”。
  - 个人层说明风格/格式只约束正文文字，卡片和文档版式按产品规则。
- 插件自带 `visualize` skill（rank 600）默认交互优先、允许静态图走 Mermaid、要求读 `references/design.md`。Moss 用 `moss-visualize-skill` 在 rank 250 注册同名 skill：
  - 静态优先：默认不写脚本、不用滑块/拖拽/动画；
  - 去掉“静态图可以改用 Mermaid”的回退；
  - 不强制读 `design.md`/`charts.md`；
  - 保留 fragment 硬规则、主题变量、图片 `data-viz-src`、`update`、1MB 上限。
- `moss-visualize-guidance` 只负责“什么时候值得出图、怎么摆”，只对非 SUBAGENT 会话注册（MAIN/WORKER 以及尚未分类的会话）；不再提 `result_submit`/`present`，也不覆盖角色收口。
- 如果 MiMo 仍然优先写交互脚本或退回 Mermaid，调整 Moss skill 的措辞，而不是再加一层优先级。

## 2. 数据模型

无新表、无迁移。

| 数据 | 位置 | 生命周期 | 说明 |
|---|---|---|---|
| `visualize` 调用 | Session JSONL 的 tool call | 会话 | 参数含 `fragment`、`title`、`mode`、`summary`、`path`、`old_str`、`new_str` |
| 工具结果 | Session JSONL 的 tool result | 会话 | 模型可见文本是一行确认 + `warnings` + `imageReport`；完整 fragment 只在持久化/呈现元数据里供回放 |
| 卡片文件 | `$DSH_HOME/visualize/sessions/<session>/<slug>-<hash>.<style>[.page].html` | 插件不自动清理 | 按会话隔离；`update` 改写同一个文件 |
| 图片 | `$DSH_HOME/visualize/sessions/<session>/images/` | 随卡片 | 工作区图片或公网图片；单张 ≤5MB，合计 ≤12MB，最多 16 张 |
| 卡片状态 | 浏览器 localStorage | 浏览器 | 滑块、选项、输入等；按会话与卡片分开，不上传 |

- 卡片文件在 workspace 之外，不进入 `ResultPack`；v29 做文件交付时再决定是否导出。
- **保留策略是开放问题**：插件不自动清理；Moss 需要定时间/容量上限，避免 DSH_HOME 无限增长。

## 3. 接口

### 3.1 工具

| 参数 | 必填 | 含义 |
|---|---|---|
| `action` | 否 | `create`（默认）或 `update` |
| `fragment` | create 必填 | 内联 HTML/SVG fragment；不带文档骨架 |
| `title` | update 必填；create 建议 | 卡片标题；create 缺省为 `Visualization`，Moss 约定总是给 |
| `mode` | 否 | `inline`（默认）、`wide`、`page` |
| `summary` | page 建议 | 页面 launcher 的一行说明；Moss 约定 page 必须给 |
| `path` | update 必填 | 卡片路径，按工具返回的原样传 |
| `old_str` / `new_str` | update 必填 | 精确替换；旧文本必须唯一 |

模型可见的工具结果：一行确认、`path`、`sizeBytes`、`warnings`、`imageReport`；不回显 fragment。完整 fragment 保留在持久化/呈现元数据里供会话回放，不回灌模型上下文。

### 3.2 Profile 配置

```yaml
- id: dsh-visualize
  name: '@nagi-ovo/dsh-visualize'
```

默认 `style: whale`；v28 不做风格切换。

### 3.3 包依赖

```json
{
  "dependencies": {
    "@deepseek-ai/dsh-llm-pi-ai": "0.2.3-alpha.3",
    "@nagi-ovo/dsh-visualize": "0.1.11"
  }
}
```

```yaml
# pnpm-workspace.yaml（pnpm 11+ 只从这里读 settings，package.json#pnpm 已被忽略）
overrides:
  "@deepseek-ai/dsh-fs": 0.2.3-alpha.3
  "@deepseek-ai/dsh-llm": 0.2.3-alpha.3
  "@deepseek-ai/dsh-sandbox-policy": 0.2.3-alpha.3
  "@deepseek-ai/dsh-session": 0.2.3-alpha.3
  "@deepseek-ai/dsh-skill": 0.2.3-alpha.3
  "@deepseek-ai/dsh-tools": 0.2.3-alpha.3
```

2026-12-13 hotfix 起，profile 的 DSH 依赖与生产 DSH 0.2.3-alpha.3 对齐；`overrides` 把 visualize 的 6 个 dsh-* peer 钉在 alpha.3，并开启 `autoInstallPeers`。overrides 必须写在 `pnpm-workspace.yaml`：pnpm 11+ 不再读 `package.json#pnpm`，只发 warning，visualize 的 peer 会解析到 0.3.0 预发布。`cordis`/`schemastery` 不钉：它们由 DSH bundles 的 `~4.2.0-alpha.2`/`~3.20.0-alpha.2` 解析（4.2.0/3.20.0），和 Host 保持一致。只改 `dsh-llm-pi-ai` 版本不够。

### 3.4 渲染与安全

- **fragment lint**：`VZ` 错误会阻止渲染；warnings 随卡片返回，模型可 `update` 修正。
- **iframe**：不透明源 sandbox；CSP 阻断 `fetch`/XHR/WebSocket/表单；外部静态资源只允许固定 CDN（cdnjs、esm.sh、jsDelivr、unpkg、Google Fonts、Bunny Fonts），要求 pin 版本。
- **图片**：`data-viz-src` 工作区路径或公网 URL；Host 读取/下载后以 `data:` URL 交给 iframe；拒绝 loopback、内网、link-local；限制大小与格式。
- **卡片状态**：localStorage，按会话与卡片分键；不上传。
- **折叠展示**：Client 的 `TurnCards` 在工具过程折叠时把卡片再显示在最终回答下方；这是本版换插件的主要原因。
- **page 模式**：launcher 卡片 + 独立标签页；新标签页里的内容仍在同样 sandbox/CSP 的 iframe 里运行。

## 4. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| **v28.0** | 换插件、Moss guidance、Moss visualize skill 覆盖、角色/公共提示词收敛、profile 依赖、单元测试、本地 DSH 走查 | A1–A13；真实 MiMo 在预发跑 T2/T3/T4/T5/T6/T10/T11/T12/T13 |
| **v28.1**（按需） | 如果 MiMo 仍优先写交互脚本或退回 Mermaid，调整 Moss skill 措辞 | 静态图卡片化 |
| **v29** | HTML 报告文件交付 / ResultPack 产物卡 | 依赖 v27 合并 |
| **v30** | Office 编辑（`dsh-onlyoffice`） | 独立交付单元 |
| **v31** | 飞书文档渲染（可选适配器） | 先做 Web Component spike |

## 5. 开放问题

| # | 问题 | 当前倾向 |
|---|---|---|
| 1 | Moss skill 覆盖是否稳定：插件以后改 rank 或 skill 名怎么办？ | 安装测试守住 rank 250 < 600；升级插件时跑 T1 + “available_skills 里 visualize 描述是 Moss 版” |
| 2 | 折叠回合时，卡片是否真的显示在最终回答下方？ | 这是换插件的核心原因；预发 T12 验证 |
| 3 | page 模式在 TWA/移动端能否打开、缩略图是否正常？ | 桌面 Web 必须通过 T13；TWA/移动端不行就记录限制 |
| 4 | 卡片存储在 `$DSH_HOME/visualize/sessions/`，何时清理？ | v28 先记录占用；v28.1 定保留策略 |
| 5 | 图片路由的 SSRF/大小限制是否满足 Moss 安全边界？ | 预发 T5；保留插件的公网地址过滤 |
| 6 | MiMo 生成 fragment 的质量是否足够？ | 先做简单 SVG/标准图表；复杂交互不在本版 |
| 7 | 与 Moss 自定义 workbench client 是否冲突？ | 插件走 DSH 的卡片槽；预发验证 |

## 6. 安全边界

- 不新增 Control API；卡片文件在 `$DSH_HOME` 下，按会话隔离；不写 workspace。
- fragment 走 lint；iframe 不透明源 + CSP；外部资源白名单；图片走 Host 路由并做 SSRF 防护。
- 不接触密钥；文件隔离仍是 Principal UID + POSIX 权限。
- 第三方插件 BSD-3-Clause，pin `0.1.11`；合并前 review `lib/index.js`、`lib/client.js` 与 skill 资源。
- Tool Guard 开启时：`visualize` 已进目录与默认允许集；卡片的 `path` 是 DSH_HOME 下插件文件，不参与工作区路径校验，避免 `E_PATH_ESCAPE`。
- 回滚：移除 `@nagi-ovo/dsh-visualize` 依赖、`dsh-visualize` 行、`moss-visualize-skill` 行与 `moss-visualize-guidance` 行，重跑 bootstrap；不涉及数据迁移。

## 7. 验证

见 [测试方案](test-plan.md)。本地能跑：`node --test web/test/install-profile.test.mjs web/test/moss-visualize-guidance.test.mjs web/test/moss-visualize-skill.test.mjs web/test/moss-session-prompt.test.mjs web/test/moss-role-tools.test.mjs web/test/moss-tool-guard.test.mjs`、`python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`。真实 MiMo 出图、折叠展示、page 模式与移动端在预发执行，本地记为未执行。
