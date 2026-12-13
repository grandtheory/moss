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
       ├─ bundled skill: visualize（设计契约、图表、交互示例）
       ├─ 卡片存储：$DSH_HOME/visualize/sessions/<session>/
       ├─ fragment lint gate + self-repair
       └─ 图片嵌入：工作区文件 / 公网图片，SSRF 防护与大小限制
  └─ moss-visualize-guidance
       └─ 系统提示词段落 moss:visualize
```

- **不新增 core 端口、不新增 Control API、不新增数据库表**。
- 插件是 `moss-web` profile 的一个依赖；Host 半部注册工具、skill 与卡片存储，Client 半部注册卡片视图。
- 卡片 fragment 不写进用户 workspace；存在 `$DSH_HOME/visualize/sessions/` 下，按会话隔离。

### 1.2 数据流

```text
1. 模型加载 visualize skill（或直接读 Moss guidance）
2. 调 visualize({
     fragment: "内联 HTML/SVG",
     title, mode: "inline" | "wide" | "page",
     summary?（page 必填）, action: "create"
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
| `web/src/install-profile.mjs` | `dependencies` 增加 `@nagi-ovo/dsh-visualize: 0.1.11`，插件列表增加 `moss-visualize-guidance` | 让 profile 的 `pnpm install` 拉到插件，并复制 Moss 提示词插件 |
| `web/src/cordis.patch.yml` | `insert` 增加 `moss-visualize-guidance` 与 `dsh-visualize` 行 | 让 Host 组合挂载提示词与可视化插件 |
| `web/src/moss-visualize-guidance.mjs` | 新增 | 注入“结论先行 / 何时出图 / 多图叙事 / 静态图也用卡片”的系统提示词段落 |
| `docs/versions/v28-result-presentation/*` | 新增 | 交付文档 |
| `docs/decisions/0030-inline-visualizer.md` | 新增 | 决策记录 |

`install-profile.mjs` 把 `web/src/cordis.patch.yml` 原样复制到 `$DSH_HOME/profiles/<profile>/cordis.patch.yml`；`@nagi-ovo/dsh-visualize` 由 pnpm 装进 profile 的 `node_modules`。

### 1.4 与提示词的关系

- `web/src/moss-session-prompt.mjs` 的 `COMMON_TEXT` 已要求“第一句就是结论”；本版不改这个文件（v27 正在占用）。
- 插件自带 `visualize` skill，覆盖设计契约、Chart.js 图表、交互示例、`mode: "page"` 布局和 fragment 规则。
- **Moss 的覆盖**：插件 skill 说“静态节点图可以给 Mermaid、不必出卡片”；但 Moss 的产品目标是让非技术用户直接看到结论，且 DSH 聊天不保证渲染 Mermaid。因此 `moss-visualize-guidance` 明确要求：静态流程图/架构图/对比图也用 `visualize` 卡片，只有用户明确要 Mermaid 源码或可复制代码时才给 Mermaid。
- 如果 MiMo 仍然优先听 skill 而不是 Moss guidance，v28.1 调整 guidance 的措辞或顺序。

## 2. 数据模型

无新表、无迁移。

| 数据 | 位置 | 生命周期 | 说明 |
|---|---|---|---|
| `visualize` 调用 | Session JSONL 的 tool call | 会话 | 参数含 `fragment`、`title`、`mode`、`summary`、`path`、`old_str`、`new_str` |
| 工具结果 | Session JSONL 的 tool result | 会话 | 一行确认 + `warnings` + `imageReport`；不回显 fragment |
| 卡片文件 | `$DSH_HOME/visualize/sessions/<session>/<title>-<hash>.<style>.html` | 插件不自动清理 | 按会话隔离；`update` 改写同一个文件 |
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
| `title` | create 建议、update 必填 | 卡片标题 |
| `mode` | 否 | `inline`（默认）、`wide`、`page` |
| `summary` | page 必填 | 页面 launcher 的一行说明 |
| `path` | update 必填 | 卡片路径，按工具返回的原样传 |
| `old_str` / `new_str` | update 必填 | 精确替换；旧文本必须唯一 |

工具结果：一行确认、`path`、`sizeBytes`、`warnings`、`imageReport`；不返回 fragment。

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
    "@deepseek-ai/dsh-llm-pi-ai": "0.2.3-alpha.2",
    "@nagi-ovo/dsh-visualize": "0.1.11"
  }
}
```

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
| **v28.0** | 换插件、Moss guidance、profile 依赖、单元测试、本地 DSH 走查 | A1–A12；真实 MiMo 在预发跑 T2/T3/T6/T10/T11/T12 |
| **v28.1**（按需） | 如果 MiMo 仍优先 Mermaid，或 page/TWA 有阻塞，调整 guidance 或配置 | 静态图卡片化；page 模式可用或记录限制 |
| **v29** | HTML 报告文件交付 / ResultPack 产物卡 | 依赖 v27 合并 |
| **v30** | Office 编辑（`dsh-onlyoffice`） | 独立交付单元 |
| **v31** | 飞书文档渲染（可选适配器） | 先做 Web Component spike |

## 5. 开放问题

| # | 问题 | 当前倾向 |
|---|---|---|
| 1 | 插件的 skill 说“静态图可以用 Mermaid”，Moss guidance 要求用卡片；MiMo 听谁的？ | 先按 guidance 跑 T2；TCP/流程类仍出 Mermaid 就调整措辞或顺序 |
| 2 | 折叠回合时，卡片是否真的显示在最终回答下方？ | 这是换插件的核心原因；预发 T12 验证 |
| 3 | page 模式在 TWA/移动端能否打开、缩略图是否正常？ | T6/T13；不行就记录限制，v28 只保证 inline/wide |
| 4 | 卡片存储在 `$DSH_HOME/visualize/sessions/`，何时清理？ | v28 先记录占用；v28.1 定保留策略 |
| 5 | 图片路由的 SSRF/大小限制是否满足 Moss 安全边界？ | 预发 T5；保留插件的公网地址过滤 |
| 6 | MiMo 生成 fragment 的质量是否足够？ | 先做简单 SVG/标准图表；复杂交互不在本版 |
| 7 | 与 Moss 自定义 workbench client 是否冲突？ | 插件走 DSH 的卡片槽；预发验证 |

## 6. 安全边界

- 不新增 Control API；卡片文件在 `$DSH_HOME` 下，按会话隔离；不写 workspace。
- fragment 走 lint；iframe 不透明源 + CSP；外部资源白名单；图片走 Host 路由并做 SSRF 防护。
- 不接触密钥；文件隔离仍是 Principal UID + POSIX 权限。
- 第三方插件 BSD-3-Clause，pin `0.1.11`；合并前 review `lib/index.js`、`lib/client.js` 与 skill 资源。
- 回滚：移除 `@nagi-ovo/dsh-visualize` 依赖、`dsh-visualize` 行与 `moss-visualize-guidance` 行，重跑 bootstrap；不涉及数据迁移。

## 7. 验证

见 [测试方案](test-plan.md)。本地能跑：`node --test web/test/install-profile.test.mjs web/test/moss-visualize-guidance.test.mjs`、`python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`。真实 MiMo 出图、折叠展示、page 模式与移动端在预发执行，本地记为未执行。
