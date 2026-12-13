# v31 网页出口与搜索 · 技术设计

## 架构

决策理由见 [ADR 0033](../../decisions/0033-web-egress-and-search.md)，本节只写组件与数据流。

```text
GitHub Actions · Online Build
  deploy/egress/fetch.sh ──下载并校验──> moss-online-egress 产物
                                           mihomo
                                           mihomo.sha256
                                           geosite.dat
                                           geosite.sha256
                                           version

GitHub Actions · Online Deploy
  secrets.PROD_RESIDENTIAL_PROXY ─┐
  deploy/egress/render.sh ────────┴─> incoming/<sha>/
                                        mihomo / geosite.dat（来自 Build）
                                        mihomo-config.yaml（含住宅凭据，0600）
                                        egress.conf（代理变量，0600）
                                        mihomo.service
                                        moss-portal-egress.conf（drop-in）
  workflow 直接写 ──────────────────> portal.env（含 WEB_SEARCH_KEY、DSH_WEB_SEARCH_PROVIDER）
  deploy.sh install_egress() ──> /opt/moss/prod/egress/*
                                 /etc/moss/prod/egress.conf
                                 /etc/systemd/system/mihomo.service
                                 /etc/systemd/system/moss-portal.service.d/egress.conf
                                 systemctl enable + restart mihomo
  deploy.sh deploy() ──> 切 current，重启 moss-portal

moss-portal（Java；unit 是 User=moss，systemd 以 root 读完 EnvironmentFile 再降权）
  └─ EnvironmentFile=/etc/moss/prod/portal.env（WEB_SEARCH_KEY / DSH_WEB_SEARCH_PROVIDER）
     EnvironmentFile=/etc/moss/prod/egress.conf（drop-in：HTTP_PROXY / HTTPS_PROXY / NO_PROXY）
  └─ DshWebHost.childEnvironment() 继承 System.getenv()
       HostEnvironment.scrub() 不删上述变量
       dsh（Node）启动时 dsh-http-proxy 安装全局 dispatcher

Host · moss-web-search 插件
  └─ ctx.web.registerSearchProvider({ id: 'moss', ... })
       └─ POST https://open.feedcoopapi.com/search_api/web_search
            （NO_PROXY 命中，直连）
```

组件边界：

- **出口**只属于部署面：`deploy/egress/*`、`deploy/online/{deploy,host-check}.sh`、`online-{build,deploy}.yml`。`bootstrap.sh` 已核对，本期不改；不改 core 端口、不改 Java。
- **搜索**只属于 Host 插件面：`web/src/moss-web-search.mjs` + `cordis.patch.yml` + `install-profile.mjs`。模型仍只看到 DSH 的 `web_search`。
- **共享面**：部署脚本、workflow、`install-profile.mjs`、`cordis.patch.yml`；本 PR 一次改完，其他分支不得并行改这些文件。
- `moss-web-search` 同时挂在顶层与子代理 preset；`apply()` 先用 `ctx.web.listProviders()` 查同 id，重复注册错误也吞掉，保证同一 Host 进程只注册一次。

## 数据模型

没有数据库；只有主机上的文件与进程环境。

| 路径 | 权限/属主 | 内容 | 谁写 |
|---|---|---|---|
| `/opt/moss/prod/egress/mihomo` | 0755 root | 钉版本的 mihomo 二进制 | `deploy.sh install_egress()` |
| `/opt/moss/prod/egress/geosite.dat` | 0644 root | 钉 SHA 的 geosite 数据 | 同上 |
| `/opt/moss/prod/egress/config.yaml` | 0600 root | mihomo 配置，含住宅凭据 | 同上（从 incoming 安装） |
| `/opt/moss/prod/egress/version` | 0644 root | `mihomo <version>` | 同上 |
| `/etc/moss/prod/egress.conf` | 0600 root | `HTTP_PROXY`/`HTTPS_PROXY`/`NO_PROXY` | 同上 |
| `/etc/systemd/system/mihomo.service` | 0644 root | 服务单元 | 同上 |
| `/etc/systemd/system/moss-portal.service.d/egress.conf` | 0644 root | `EnvironmentFile=-/etc/moss/prod/egress.conf` | 同上 |
| `/srv/moss/prod/incoming/<sha>/{mihomo,geosite.dat,...}` | 0700 root | 发布输入 | workflow |

进程环境（由 `egress.conf` 与 `portal.env` 进入 portal/Host）：

| 变量 | 值 | 来源 |
|---|---|---|
| `HTTP_PROXY` / `HTTPS_PROXY` | `http://127.0.0.1:7890` | 渲染固定 |
| `NO_PROXY` | `localhost,127.0.0.1,::1,api.xiaomimimo.com,skillmasterai.com,aliyuncs.com,grandtheory.cn,open.feedcoopapi.com` | 渲染固定 |
| `WEB_SEARCH_KEY` | 火山 API key | `PROD_WEB_SEARCH_KEY` secret |
| `DSH_WEB_SEARCH_PROVIDER` | `moss` | portal.env 固定 |

`mihomo` 配置结构（由 `deploy/egress/render.sh` 生成）：

- `mixed-port: 7890`，`bind-address: 127.0.0.1`，`allow-lan: false`，`mode: rule`。
- `listeners`：`127.0.0.1:7891` 绑定 `egress` 选择组（默认住宅、可切直连），`127.0.0.1:7892` 强制 `DIRECT`（预留给未来的 provider 精确控制）。
- `proxies`：`residential`，`type: http`，`tls: true`，server/port/username/password 来自 `PROD_RESIDENTIAL_PROXY`（只接受 `https://` 形式，凭据必须百分号编码）。
- `proxy-groups`：`egress` 选择 `[residential, DIRECT]`。
- `geodata-mode: true`，读取同目录 `geosite.dat`。
- `dns`：监听 `127.0.0.1:1053`，上游 `223.5.5.5`、`119.29.29.29`，只用于 mihomo 自己解析代理服务器域名。
- `rules`：私网 IP 直连；`GEOSITE,cn,DIRECT`；`DOMAIN-SUFFIX,cn,DIRECT`；`DOMAIN-SUFFIX` 覆盖 `xiaomimimo.com`、`skillmasterai.com`、`aliyuncs.com`、`feedcoopapi.com`、`grandtheory.cn`、`qq.com`；`MATCH,egress`。
- `log-level: warning`（排障时临时改 `info`，不长期记录逐请求路由）。

## 接口

### 1. DSH search provider

插件 `web/src/moss-web-search.mjs` 导出 `name = 'moss-web-search'`、`inject = ['web']`、`apply(ctx)`；`apply` 调用：

```js
ctx.web.registerSearchProvider({
  id: 'moss',
  title: 'Volcengine',
  description: {
    en: 'Volcengine web search; returns citeable sources only.',
    'zh-cn': '火山引擎联网搜索；只返回可引用的来源。',
  },
  available: () => Boolean(key),
  ready: async () => Boolean(key),
  search: (request, signal) => search(request, signal),
})
```

`request` / 返回形状以 `@deepseek-ai/dsh-web` 的 `WebSearchRequest` / `WebSearchResult` 为准：

| 字段 | 方向 | 说明 |
|---|---|---|
| `request.query` | 入 | 查询词 |
| `request.maxResults` | 入 | 上限；本 provider 取 `min(maxResults ?? 10, 10)` 作为请求 `Count` |
| `result.sources[]` | 出 | `{ url, title, snippet, summary, publishedAt? }`，按 URL 去重 |
| `result.content` | 出 | 不提供（火山返回来源，不生成答案） |
| `result.truncated` | 出 | 固定 `false`；由 seam 按 `maxResults` 截断 |

工具层（`dsh-tool-web`）的入参是 `queries: string[]`，seam 对每条 query 各调用一次 provider；`maxResults` 来自 `tool-web.searchMaxResults` 配置（默认 10），不是模型可传参数。`result.truncated` 由 seam 在截断时改写。

### 2. 火山引擎 HTTP 契约

```http
POST https://open.feedcoopapi.com/search_api/web_search
Authorization: Bearer <WEB_SEARCH_KEY>
Content-Type: application/json
X-Traffic-Tag: skill_web_search_common

{"Query":"<query>","SearchType":"web","Count":10,"NeedSummary":true}
```

响应映射：

| 火山字段 | 来源字段 |
|---|---|
| `Result.WebResults[].Url` | `url` |
| `Result.WebResults[].Title` | `title` |
| `Result.WebResults[].Snippet` | `snippet` |
| `Result.WebResults[].Summary` | `summary` |
| `Result.WebResults[].PublishTime` | `publishedAt`（原样，若为空则省略） |

错误映射（provider 插件运行在 profile 里，**不 import** `@deepseek-ai/dsh-web`）。工具管线的 `errorInfo()` 只认 `instanceof HarnessError`，而 profile 里的 `@deepseek-ai/dsh-error` 与 dsh 安装的是两份模块，跨安装的 `instanceof` 不成立；因此 provider 抛普通 `Error`，`code` 同时写进消息前缀（`[WEB_PROVIDER_…]`），工具结果与日志都能看到稳定标记：

| 情况 | 表现 |
|---|---|
| HTTP 401/403（含非 JSON 错误体）、`invalid_api_key`/`10403`/`100013` | `[WEB_PROVIDER_CREDENTIAL_MISSING] 火山搜索鉴权失败…` |
| `10406` / `10407` | `[WEB_PROVIDER_QUOTA_EXHAUSTED] 火山搜索免费额度已耗尽…` |
| `700429` | `[WEB_PROVIDER_RATE_LIMITED] 火山搜索触发限流…` |
| 超时 | `[WEB_PROVIDER_ERROR] 火山搜索超时`，`cause` 保留 |
| 其它网络错误 | `[WEB_PROVIDER_ERROR] 火山搜索请求失败：…`，`cause` 保留 |
| 其它非 2xx | 带状态码的 `WEB_PROVIDER_ERROR` |
| 调用方取消 | 原样冒泡，不包装成超时 |

火山错误可能是 HTTP 200 + `ResponseMetadata.Error`（实测 `invalid_api_key`），先看错误体再看 HTTP 状态；`Code` 不是已知错误码时再退到数字 `CodeN`。`Result` 存在但没有 `WebResults` 时按零结果返回。

请求超时 20s，并与调用方的 `AbortSignal` 合并；日志只记录 `backend=moss`、结果数、query 长度、耗时、错误码，不记录 key 与完整 query。

### 3. 启用与选择

- `web/src/cordis.patch.yml`：base bundle 的 `tool-web` 默认 `search: true`（只显式写了 `fetch: true`），主 Agent 不需要覆盖；子代理 preset 的 `tool-web` 显式补 `search: true`；在顶层和子代理 preset 各插入一行 `moss-web-search`。
- `web/src/install-profile.mjs` 的插件列表加入 `moss-web-search`，单文件复制为 `plugins/moss-web-search/index.mjs`。
- `DSH_WEB_SEARCH_PROVIDER=moss` 写入 `portal.env`；DSH `dsh-web` 构造时读取该变量并固定选择。Tool Guard 启用时，`online-deploy.yml` 会把 `web_search`/`web_fetch` 追加进内置 allow 列表。
- `web/src/moss-session-prompt.mjs` 的 `moss:session-facts` 增加一句：`web_search` 返回来源、正文用 `web_fetch`；被墙站点由出口策略处理；登录型站点交给专门 Skill。

### 4. 构建与部署接口

- 新增 `deploy/egress/egress.env`：钉 `MIHOMO_VERSION`、linux amd64/arm64 的 `MIHOMO_*_SHA256`、目标架构 `EGRESS_ARCH`、`GEOSITE_URL`、`GEOSITE_SHA256`（值与 SHA 只在这里维护）。geosite 用 Loyalsoldier 的日期 tag（不可变），不跟随 MetaCubeX 的可变 `latest`。
- 新增 `deploy/egress/fetch.sh <dir>`：按 `EGRESS_ARCH` 下载 mihomo/geosite，校验 SHA，写 `version`；构建失败即上游变化。
- 新增 `deploy/egress/render.sh <out-dir>`：只从 `RESIDENTIAL_PROXY` 渲染 `mihomo-config.yaml` 与 `egress.conf`（`WEB_SEARCH_KEY` 不经过它）；只接受 `https://`，拒绝换行与未编码的 `#/?/`；`umask 077`。
- 构建 `online-build.yml`：调用 `fetch.sh`，再用刚下载的 mihomo 和 geosite 解析一份假凭据配置（`mihomo -t`），上传 `moss-online-egress`。
- 部署 `online-deploy.yml`：用 GitHub API 判断目标 build 是否有 egress 产物，有才下载（下载失败即失败，不静默降级）；调用 `render.sh`；把 egress 文件 rsync 到 `incoming/<sha>/`；`portal.env` 增加 `WEB_SEARCH_KEY` 与 `DSH_WEB_SEARCH_PROVIDER`；`deploy.sh` 增加 `install_egress()`。
- `install_egress()`：校验 SHA → 用新二进制/新 geosite 跑 `mihomo -t` → 备份现有文件 → 逐个原子替换 → `daemon-reload` → `systemctl enable` + `restart` → 等 active。备份之前的失败不碰线上文件；备份之后的替换/`daemon-reload`/restart/等 active 失败都会逐项恢复备份（含手工迁移前的 unit/drop-in），deploy 停在旧 release；`systemctl enable` 失败只告警（本次服务已起，开机自启待人工修）；备份完全为空（首次安装）时撤掉刚装的文件并停掉单元。
- `host-check.sh`：若 `/opt/moss/prod/egress/version` 存在，则硬校验 `mihomo` 版本、`mihomo.service` active、7890/7891/7892 监听、`config.yaml`/`egress.conf` 0600；不存在则输出 `note`（不计失败；首次迁移由本次 deploy 安装）。网络连通性用独立 smoke 命令验证，不放进 host-check，避免住宅代理抖动阻塞部署。
- `deploy/egress/smoke.sh`：`curl -x http://127.0.0.1:7890` 访问 `https://www.google.com`、`https://x.com`、`https://www.anthropic.com`、`https://api.xiaomimimo.com`、`https://console.skillmasterai.com`；海外要求 2xx/3xx，国内端点拿到 2xx/3xx/4xx 就算连通（5xx 记失败）；耗时打印给人看，用于第 6 关验证与排障。

### 5. 回滚与失败语义

- `install_egress()` 失败：deploy.sh 在切 `current` 前退出，旧 release 继续服务。固定顺序是：校验 → `mihomo -t` → 备份 → 原子替换 → `daemon-reload` → `enable` + `restart` → 等 active。配置在替换前已用即将安装的二进制解析过；备份之后的任何失败都逐项恢复备份并重启旧配置，`version` 只随恢复一起回退。备份为空（首次安装）失败则撤掉新文件、停掉并禁用单元，主机回到没有出口的状态。
- 回滚到旧 release：workflow 先查目标 build 是否有 `moss-online-egress` 产物；没有则跳过下载/渲染/上传，`install_egress()` 看到 incoming 没有 `mihomo` 且主机已有 `/opt/moss/prod/egress/version`，保留现有出口安装并继续。mihomo 与新 `egress.conf` 继续生效，旧 jar 不感知。
- 搜索 key 缺失：部署时必填校验会直接失败，不发布一个没有搜索的版本；如果运行期 key 被清空，配置了 `DSH_WEB_SEARCH_PROVIDER=moss` 的 seam 返回 `WEB_PROVIDER_CONFIGURED_UNAVAILABLE`。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| M1 出口 | `deploy/egress/*`、构建/部署 workflow、`install_egress()`、host-check、smoke | A1、A2、A3、A4 |
| M2 搜索 | `moss-web-search` 插件、组合与提示词、单元测试 | A5、A6、A8 |
| 收口 | 文档、ADR、PR；现有回归 | A7 |

两期同一分支、同一 PR 交付；M1 先落地，M2 依赖 M1 的 `NO_PROXY` 与部署写入 `portal.env` 的 `WEB_SEARCH_KEY`。

## 开放问题

1. **Q1**：host-check 是否把外网连通性做成硬检查？（当前倾向：不；服务/监听/权限硬校验，网络用 `smoke.sh` 单独跑，避免住宅代理抖动阻塞部署。）
2. **Q2**：搜索 key 放部署 secret 还是每次走 SkillMaster 的按用户 secret？（当前倾向：部署 secret；平台级能力要覆盖所有 Principal，SkillMaster secret 继续给个人 skill 用。）
3. **Q3**：mihomo/geosite 的升级节奏？（当前倾向：钉版本 + SHA，升级走 PR；不自动跟随 `latest`。）
4. **Q4**：mihomo 日志级别与请求可观测性？（当前倾向：`warning`；调试时临时改 `info`，不长期记录每个请求。）
5. **Q5**：火山额度耗尽时是否自动切 Bing？（当前倾向：先返回带错误码的可读错误；有第二后端后再做自动回落。）
6. **Q6**：子代理是否都启用 `web_search`？（当前倾向：是，研究型子代理需要；与主 Agent 同一 provider。）
