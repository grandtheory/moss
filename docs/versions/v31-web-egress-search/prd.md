# v31 网页出口与搜索 · 需求

## 用户与场景

- **Moss 使用者（李金钊、田）**：在会话里让 Agent 查资料、读网页、做调研。现在海外站点（x.com、Anthropic、Reddit）直连超时；`web_search` 不存在，模型只能抓 Bing 页面；国内站点和海外站点没有统一出口策略。
- **Moss 运维者（所有者）**：部署生产、轮换代理和搜索凭据。现在 mihomo、IPRoyal 配置是主机上手工 drop-in，重建主机或下次部署会丢失，无法复现。
- **子代理（research 类任务）**：一次任务会并发多个搜索/抓取，需要稳定的搜索后端和明确的超时、条数上限。

## 范围

### 做

1. **生产出口 Feature**：mihomo + geosite 钉版本、随 CI 构建产物分发；部署时安装、渲染配置、起 systemd 服务；portal/Host 通过 `egress.conf` 获得 `HTTP(S)_PROXY` / `NO_PROXY`。策略为国内（`GEOSITE,cn` + 指定域名）直连、其余走 IPRoyal 住宅（TLS 代理形式）。
2. **搜索 provider**：新增 `moss-web-search` 插件，向 DSH `ctx.web` 注册 `moss` search provider；后端只用火山引擎联网搜索；打开 `web_search` 工具；提供来源（title/url/snippet），不生成答案。
3. **部署与密钥**：`PROD_RESIDENTIAL_PROXY`、`PROD_WEB_SEARCH_KEY` 走 GitHub production Environment secret；部署渲染，不落仓库；配置 0600。
4. **可观测与失败语义**：搜索超时、鉴权失败、额度耗尽返回带稳定错误码的可读错误；日志记录后端、耗时、结果数，不记录 key。
5. **文档**：ADR 0033、v31 技术设计、测试方案、部署 README 更新。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 知乎、小红书、微博等登录型/强反爬站点 | 需要登录态、浏览器渲染或专用数据 API；通用代理无法解决 | 出现明确的业务需求，由专门 Skill 承接时 |
| 第二个搜索后端（Brave/Tavily/Exa） | 先验证火山单后端覆盖率与成本；provider 内部已留 backend 接口 | 真实查询出现明显海外覆盖缺口时，加为内部后备，不改工具 |
| MiMo 原生搜索 | 需控制台开通插件，且每次搜索附带模型 token 成本；火山已够用 | 用户启用插件且希望统一到小米生态时 |
| 自定义 fetch provider / 站点适配器 | `web_fetch` + mihomo 已能访问外网；跨源 302 由模型直接抓目标地址 | 出现大量站点级需求时 |
| 浏览器渲染服务（Playwright） | 资源与维护成本高，本期无 Tier D 需求 | 决定做登录型站点时 |
| Staging 出口代理 | 预发没有住宅代理密钥；本期只做生产 | 预发需要真实验证外网时 |
| 自动轮换代理/搜索密钥 | 本期人工轮换；密钥轮换涉及供应商控制台 | 密钥数量或轮换频率上升时 |

> 已合并的 v28/v30 文档曾把「v31」写成未来能力；版本号按现有最大号递增，本单元占用 v31，旧预测以本目录为准。

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `deploy/egress/*`（新增） | 否 | 生产部署 |
| `deploy/online/deploy.sh`、`host-check.sh`（`bootstrap.sh` 已核对，本期不改） | **是**（部署脚本） | 所有生产部署与回滚 |
| `.github/workflows/online-build.yml`、`online-deploy.yml`、`ci.yml`（加 `test-render`） | **是**（CI/CD） | 所有生产发布与 PR 检查 |
| `web/src/install-profile.mjs`、`web/src/cordis.patch.yml` | **是**（profile 组合） | 所有 Host |
| `web/src/moss-web-search.mjs`、`web/test/moss-web-search.test.mjs`（新增） | 否 | 所有 Host 的 web_search |
| `web/src/moss-session-prompt.mjs`（搜索指引一句） | 否 | 所有会话 |
| `docs/versions/v31-web-egress-search/*`、`docs/decisions/0033-*` | 否 | 交付文档 |
| `deploy/online/README.md` | 是（部署手册） | 运维 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 新发布在全新/现有生产主机上可复现安装 mihomo + geosite 并启动 | 用发布产物跑一次部署；`systemctl is-active mihomo`；host-check 通过 |
| A2 | 出口策略正确：国内域名直连、海外域名走住宅 | `curl -x 7890` 国内/海外各一个 URL；海外 2xx/3xx，国内拿到 2xx/3xx/4xx 且耗时低于海外（5xx 记失败）；必要时临时把 `log-level` 调 `info` 看一次路由 |
| A3 | 代理配置不再依赖手工 drop-in | 删除手工 drop-in 后重新部署，portal/Host 仍有代理环境；`systemctl cat` 显示生成的 `egress.conf` |
| A4 | 密钥不落仓库、不落日志，配置 0600 | 仓库 grep 无密钥；主机配置权限检查；搜索日志无 key |
| A5 | `web_search` 对中文和英文查询都返回来源 | 模型调用 `web_search`（中/英各一条）返回 ≥3 条来源；provider id 为 `moss` |
| A6 | 搜索失败有稳定错误码和可读消息，不拖垮会话 | 用错误 key/断网/超时各跑一次，工具结果带 `[WEB_PROVIDER_…]` 前缀与可读文案；会话继续 |
| A7 | 现有 `web_fetch`、visualize、SkillMaster 无回归 | 现有 web tests + `mvn verify` 绿；生产走查 `web_fetch` 与 visualize |
| A8 | 搜索有上限和耗时记录 | 单次查询结果 ≤ 10、超时 ≤ 20s；日志有 `backend=moss`、`resultCount`、`latencyMs` |

## 依赖与前置

- 现有 IPRoyal 住宅代理凭据可用（已实测 HTTPS 代理形式可访问被墙站点）。
- 火山引擎联网搜索 key 可用（SkillMaster secret「联网搜索Key」，已实测 3 条结果、728ms）。
- DSH `0.2.3-alpha.3` 的 `ctx.web.registerSearchProvider` 契约已确认。
- GitHub `production` Environment 可写 secret；生产主机可用发布 workflow 部署。
- mihomo 与 geosite 的固定版本和 SHA256 可在构建时下载并校验。
