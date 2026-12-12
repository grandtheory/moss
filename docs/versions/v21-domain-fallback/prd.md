# v21 生产域名兜底 · 需求

> 状态：需求已确认（2026-12-12）。版本号 v21：v20 预留给子代理能力（`feat/v20-session-subagents`），本单元避让。
>
> 背景：2026-12-12 起 `moss.grandtheory.cn` 被阿里云按「ICP 备案不合规」阻断（国内 HTTP 403 备案页、HTTPS 握手后被注入 RST；境外与服务器本机不受影响）。线上已手工切到已备案的 `moss.skillmasterai.com`。本版本把这套切换收进仓库，避免下次重建主机或重跑 bootstrap 时丢失。

## 用户与场景

**用户**：所有使用 Moss Web 工作台的内部成员（所有者、小田等）。

**场景**：早上打开 `https://moss.grandtheory.cn` 想进工作台，登录页和接口全部失败；换成 `https://moss.skillmasterai.com` 能正常登录、进入工作台。

**现在用什么替代**：手工操作——新域名 DNS 已有；证书用 acme.sh 签好；nginx 加了一个手写 vhost；`portal.env` 手工改了两行并重启；GT 仓库变量加入新回调并重新部署；Moss `production` Environment 变量 `PROD_BASE_URL` 已改。这些行为没有进仓库，下一步部署或重建主机会被覆盖。

## 范围

### 做

1. **部署模板支持主域名 + 旧域名**
   - bootstrap 接受一个主域名与**至多一个**旧域名（例如 `MOSS_PROD_DOMAIN=moss.skillmasterai.com`、`MOSS_PROD_LEGACY_DOMAINS=moss.grandtheory.cn`）。
   - 主域名继续反向代理到 `127.0.0.1:<port>`；旧域名 80 上除 ACME challenge 外统一 301，443 上 301 到主域名，不另起第二份 base URL。
   - 主域名与旧域名各用一份证书；证书仍由 acme.sh 在主机上签发（沿用 `dns_ali`），bootstrap 只消费证书路径，并在装配前校验证书覆盖对应域名。
2. **流水线基址与回调保持单一来源**
   - `PROD_BASE_URL` 继续是唯一基址：部署时据此渲染 `MOSS_PORTAL_BASE_URL` 与 `MOSS_OIDC_REDIRECT_URI`。
   - `PROD_BASE_URL` 是 GitHub `production` Environment 变量（Environment 值优先于仓库级），指向主域名；旧域名的回调只保留在 GT 的允许列表里。
3. **运行手册：域名切换与回切**
   - `deploy/online/README.md` 增加清单：DNS、证书签发（每域名一份）、bootstrap 重跑、GT 变量（`GT_MOSS_REDIRECT_URIS`，新旧并存）与部署、Moss 变量与部署、验证命令。
   - 回切（备案完成后换回旧域名）用同一清单反向执行；不引入第二套流程。
4. **文档**
   - `docs/versions/v21-domain-fallback/` 三份文档；[ADR 0024](../../decisions/0024-domain-fallback-under-icp-block.md) 记录「备案阻断下的备用域名 + 旧域名 301」这一决策。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 让 portal 同时支持多个 base URL（按请求 Host 动态取） | 旧域名只需 301；改 base-url 会动 `core/portal` 与 WebSocket Origin 校验，收益不成比例 | 需要在旧域名上保留独立会话/工作台时 |
| bootstrap 自动签发与续期证书 | bootstrap 的契约是「不装包、不管证书」；acme.sh 已在主机上配置 | 运维要求全自动化时 |
| 处理 ICP 备案本身 | 所有者线下流程，代码侧无动作 | 备案完成后按回切清单操作 |
| 修 portal 卡死（2026-12-12 15:13 后对任何请求无响应，重启恢复） | 与域名无关，混入会掩盖根因 | 立即单独立 bug，不并入本版本 |
| 改 GT 仓代码 | 本次只改 GT 仓库变量并重新部署，无代码变更 | — |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `deploy/online/bootstrap.sh` | 否 | 生产主机初始化 |
| `deploy/online/render-nginx.sh`（新增） | 否 | bootstrap 的渲染入口、离线测试 |
| `deploy/online/nginx.legacy.conf.in`（新增） | 否 | 旧域名 301 站点 |
| `deploy/online/test-render-nginx.sh`（新增） | 否 | CI 与本地离线测试 |
| `deploy/online/check-nginx-domains.sh`（新增） | 否 | 角色守卫：bootstrap 拒绝静默移除现有 `server_name` |
| `deploy/online/host-check.sh`、`deploy/online/deploy.sh` | 否 | 部署前检查与 nginx/portal.env 一致性门禁；改为按 server 块判断 |
| `deploy/online/nginx.conf.in` | 否 | 复用、不改：主域名站点模板 |
| `deploy/online/README.md` | 否 | 所有者/Ops |
| `docs/versions/v21-domain-fallback/`、`docs/decisions/0024-*.md` | 否 | 所有者 |
| `.github/workflows/ci.yml` | 是（所有构建的共享 CI 入口） | CI；本版只新增一个离线渲染测试步骤 |
| `.github/workflows/online-deploy.yml` | 是（生产部署入口） | 本版未改，只受其 nginx/证书门禁约束 |
| 生产主机 nginx、证书、`portal.env` | 否（不在仓库） | 运维操作，写进运行手册 |
| GT 仓库变量与私有部署清单 | 否（私有仓） | 所有者 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 给定主域名 + 1 个旧域名，生成的 nginx 配置里：主域名 443 代理到 portal；旧域名 80（除 ACME）与 443 都是 301 到主域名 | T1 的文本断言；生产上再跑 `nginx -t` 与 `nginx -T`（T5） |
| A2 | 同一输入连续渲染两次，产物逐字节相同 | `cmp` 无差异 |
| A3 | 生产上：主域名 443 返回 302 到 OAuth；旧域名 443 返回 301 到主域名 | 两条 curl 的状态码与 `Location` |
| A4 | 浏览器在 `https://moss.skillmasterai.com` 完成 GT 登录并进入工作台；GT 对旧、新两个回调都不返回 400 | 所有者实测；`authorize` 对两个 `redirect_uri` 都是 302 |
| A5 | 文档链接检查通过；运行手册的切换/回切每一步都有命令（或注明「控制台操作」「人工验证」）与期望结果；本 PRD 每条验收在 test-plan 有对应用例 | `python3 scripts/check_docs.py` 退出 0；人工核对（T7、T8） |
| A6 | 参数反转演练（旧域名当主域名）时 301 方向正确，不实际切换生产 | 用同一渲染入口在本地/测试目录生成并断言（T3、T8） |
| A7 | `render-nginx.sh` 对非法参数（坏域名、多个/多行旧域名、旧域名缺证书、证书路径含空白、端口越界）exit 2，stderr 指明变量，stdout 不产出配置；现有站点会被移除时 bootstrap 以 exit 1 拒绝 | T4（渲染层）、T9（守卫）；bootstrap 包装层由代码评审确认 |

## 依赖与前置

- 阿里云 DNS 与 acme.sh 的 `dns_ali` 凭据已在生产主机上可用（本次签发已验证）。
- GT 身份服务 `https://id.admin.skillmasterai.com` 可从生产主机与浏览器访问；`GT_MOSS_REDIRECT_URIS` 同时保留旧、新回调（本次已更新并部署）。
- 备案状态由所有者在阿里云控制台线下跟进。
