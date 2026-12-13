# v31 网页出口与搜索 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1、T2 |
| A2 | T3 |
| A3 | T4 |
| A4 | T5 |
| A5 | T6、T7 |
| A6 | T8 |
| A7 | T9 |
| A8 | T10 |

## 用例

### T1 · 发布产物包含并校验 mihomo/geosite

- 前置：构建机可访问 GitHub releases；`deploy/egress/egress.env` 已钉版本与 SHA。
- 步骤：跑 `deploy/egress/fetch.sh <dir>`；检查 `mihomo -v`、`geosite.dat` 大小、`version` 文件；故意改一位 SHA 再跑一次。Online Build（main）会跑同一脚本，PR CI 不跑。
- 期望：第一次退出 0 且版本匹配；第二次因校验和不符退出非 0；产物目录包含 `mihomo`、`mihomo.sha256`、`geosite.dat`、`geosite.sha256`、`version`。

### T2 · 生产部署安装并启动出口服务

- 前置：生产主机已按 `deploy/online/README.md` 跑过 bootstrap（脚本取 main，不是发布 SHA）；incoming 目录已上传 egress 文件。
- 步骤：`moss-online.sh deploy <sha>`；检查 `/opt/moss/prod/egress/{mihomo,geosite.dat,config.yaml,version}`、`/etc/moss/prod/egress.conf`、drop-in、`systemctl is-active mihomo`、`ss -ltn` 的 7890/7891/7892；跑 `deploy/online/host-check.sh`。
- 期望：以上全部存在且权限正确（config/egress.conf 0600）、host-check 全绿；再部署一次相同 SHA 仍成功（幂等）。

### T3 · 出口策略：国内直连、海外住宅

- 前置：mihomo 运行；`egress.conf` 已注入 portal。
- 步骤：在主机执行 `deploy/egress/smoke.sh`；分别记录 `https://www.google.com`、`https://x.com`、`https://api.xiaomimimo.com`、`https://console.skillmasterai.com` 的状态码与耗时。国内端点拿到 2xx/3xx/4xx 即算连通（5xx 记失败）；需要确认路由时临时把 `log-level` 调 `info`，跑一条后改回。
- 期望：海外 2xx/3xx；`api.xiaomimimo.com` 与 `console.skillmasterai.com` 直连且耗时低于海外；`GEOSITE,cn` 命中。

### T4 · 不再依赖手工 drop-in

- 前置：生产主机存在旧的 `/etc/systemd/system/moss-portal.service.d/egress.conf` 手工文件。
- 步骤：删除手工 drop-in；部署本 SHA；`systemctl cat moss-portal` 检查 `EnvironmentFile=`；`/proc/<java-pid>/environ` 检查 `HTTPS_PROXY`。
- 期望：手工文件可以不存在；生成的 `egress.conf` drop-in 存在；portal/Host 仍有代理变量。

### T5 · 密钥与权限

- 前置：仓库、PR、构建日志、主机配置。
- 步骤：`git grep -nE '://[^/[:space:]]+:[^@[:space:]]+@' -- web deploy .github`，人工确认所有命中都是 `user:pass@host` 形式的占位（README 示例、渲染脚本测试、Online Build 的假代理）；检查 `/opt/moss/prod/egress/config.yaml`、`/etc/moss/prod/egress.conf`、`portal.env` 权限；触发一次搜索后查日志。
- 期望：仓库与日志无真实凭据（主机名不是密钥）；配置文件 0600 root；日志只含 `backend`/`resultCount`/`qlen`/`latencyMs`/`code`。

### T6 · 中英文搜索返回来源

- 前置：Host 已启动，`WEB_SEARCH_KEY` 有效；`web_search` 可用。
- 步骤：模型调用 `web_search({queries:['小米 MiMo 联网搜索']})` 和 `web_search({queries:['Anthropic Claude Skills engineering blog']})`。
- 期望：两次都返回 ≥3 条来源；中文查询命中中文/官方页，英文查询命中 Anthropic 官方页；来源格式为 `- [title](url)`。

### T7 · provider 选择为 moss

- 前置：Host 进程环境含 `DSH_WEB_SEARCH_PROVIDER=moss`。
- 步骤：调用 `web_search`；检查工具结果或 Host 日志中的 provider 标记；`ctx.web.listProviders()`（若可用）列出 `moss`。
- 期望：使用 `moss`，不落到 DeepSeek 搜索；未配置 key 时 `web_search` 返回 `WEB_PROVIDER_CONFIGURED_UNAVAILABLE`（部署的必填校验会先挡住缺 key）。

### T8 · 搜索失败可读

- 前置：可替换 `WEB_SEARCH_KEY` 为无效值或断开出口。
- 步骤：分别用无效 key、断网/超时、模拟 10406/700429 响应调用 `web_search`。
- 期望：返回带稳定错误码前缀的消息（`[WEB_PROVIDER_CREDENTIAL_MISSING]` / `[WEB_PROVIDER_QUOTA_EXHAUSTED]` / `[WEB_PROVIDER_RATE_LIMITED]` / `[WEB_PROVIDER_ERROR]`），会话不崩溃，文案可指导下一步。

### T9 · 无回归

- 前置：本 SHA 的依赖已安装。
- 步骤：`node --test web/test/*.test.mjs`；`mvn -B -f core/pom.xml verify`；生产走查 `web_fetch` 抓 Anthropic 页、visualize 渲染一次、SkillMaster 搜索一次。
- 期望：全部通过；`web_fetch` 仍能用；visualize 不报 `ERR_MODULE_NOT_FOUND`；SkillMaster 不受影响。

### T10 · 上限与观测

- 前置：provider 正常。
- 步骤：provider 层用 `maxResults=3` 与 `maxResults=50` 跑单测（`web/test/moss-web-search.test.mjs` 已覆盖）；工具层把 `tool-web.searchMaxResults` 配成 3 发一次 `web_search`；检查请求 `Count`、返回条数、日志字段。
- 期望：请求 `Count` 分别 ≤3 和 10；seam 截断到请求值；日志有 `backend=moss` / `resultCount` / `qlen` / `latencyMs`（失败时 `code`），无 key。

## 环境与数据

- **本地 CI**：JDK 25、Maven 3.9+、Node 24、Docker（可选）。搜索用固定 fixture 响应，不访问真实 API；`deploy/egress/test-render.sh` 用假代理 URL（`https://user:pass@127.0.0.1:12321`）验证渲染、权限与字段；`deploy/egress/fetch.sh` 在构建机真实下载并校验（Online Build on main 会跑，PR CI 不跑），并在构建里用真实 mihomo 解析渲染结果。
- **生产**：`moss-prod`；GitHub `production` Environment 设置 `PROD_RESIDENTIAL_PROXY`、`PROD_WEB_SEARCH_KEY`；用 `online-build.yml` + `online-deploy.yml` 发布。测试后不清理 mihomo（它是常驻能力）；incoming 由部署脚本清理。
- **清理**：本地 fixture 目录用临时目录，测试结束删除；生产测试不写入 Principal 数据。

## 结果

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过（生产 Linux 主机实测） | 在生产主机用 mihomo 代理跑 `fetch.sh`：mihomo 8.5MB、geosite 下载、SHA 校验、`mihomo -v`、`version` 生成、`sha256sum -c` 全部执行；命令链只在全部成功后才清理产物目录（目录已清理）。stdout 因 SSH 会话挂起未落盘。 |
| T2 | 未执行（待部署） | — |
| T3 | 通过（本地，真实 mihomo + 真实 IPRoyal） | 渲染配置 + Loyalsoldier geosite 在本地 mihomo v1.19.4 起服务：7890/7891/7892 监听；google/anthropic 经住宅 200（约 4.1–4.6s）；api.xiaomimimo 404（0.16s）、console.skillmasterai 200（0.14s）直连；geosite `cn` 108653 条。生产主机 `smoke.sh` 待部署后跑。 |
| T4 | 未执行（待部署） | — |
| T5 | 部分执行 | 仓库 `git grep` 无真实凭据（命中项都是 `user:pass@host` 占位，含 Online Build 的假代理）；主机文件权限待部署后查。 |
| T6 | 通过（本地，真实 API + 真实 Host） | 直接调用 provider 代码：中文 5 条 274ms、英文 5 条 184ms，命中 MiMo/Anthropic 官方页；真实 DSH headless Host 设置 `DSH_WEB_SEARCH_PROVIDER=moss` 后实际调用 `web_search` 并返回 3 条官方来源。 |
| T7 | 通过（本地） | 真实 Host 在 `DSH_WEB_SEARCH_PROVIDER=moss` 下工具调用成功，未落到 DeepSeek 搜索；未配置 key 的 seam 错误由单测/文档覆盖。 |
| T8 | 部分执行（单测） | `web/test/moss-web-search.test.mjs` 覆盖鉴权/额度/限流/超时/非 JSON/401/403/CodeN 回退；真实错误码响应未跑。 |
| T9 | 通过（本地） | `mvn -B -f core/pom.xml verify` BUILD SUCCESS；`node --test web/test/*.test.mjs` 227 pass；`bash deploy/egress/test-render.sh` ok；`python3 -I scripts/check_docs.py` 通过；shellcheck（warning）与 YAML 解析通过；真实 Host 经本地代理 `web_fetch` anthropic.com 返回 200。生产 visualize/SkillMaster 走查待部署。 |
| T10 | 部分执行（单测） | 单测覆盖 `Count` 上限与 `maxResults` 传参；真实 Host 日志字段待部署后采集。 |

## 已知问题

- T2、T4 依赖生产部署；结果表标「未执行（待部署）」。T8 的真实错误响应、T10 的真实 Host 日志待部署后补。
- T6/T7 的本地真实调用走 SkillMaster 注入的 key，PR CI 不跑真实 API；本地证据见 [`evidence/local-2026-12-14.md`](evidence/local-2026-12-14.md)。
- T1 的下载在 PR CI 不跑（只有 Online Build on main 跑）；egress.env 的 SHA 漂移要等 main 构建才暴露。
- T9 的生产走查要在部署后补：visualize 渲染一次、SkillMaster 面板搜索一次。
