# v21 生产域名兜底 · 技术设计

> 决策依据见 [ADR 0024](../../decisions/0024-domain-fallback-under-icp-block.md)：主域名切到已备案域名，旧域名 301 到主域名。

## 架构

生产入口只有一层 nginx，配置文件由 `deploy/online/bootstrap.sh` 从模板生成；部署流水线只渲染 `portal.env`、不生成也不写 nginx，但 `deploy.sh` 会校验 nginx 与即将安装的 `portal.env` 一致。v21 把这一层从「单域名」扩成「主域名 + 至多一个旧域名」：

```
PROD_BASE_URL（production Environment 变量）
      │  online-deploy.yml 渲染
      ▼
/etc/moss/prod/portal.env        MOSS_PORTAL_BASE_URL / MOSS_OIDC_REDIRECT_URI
      │  moss-portal.service
      ▼
127.0.0.1:18700  ← proxy_pass  ←  nginx 443（主域名）
                               ←  nginx 443（旧域名）→ 301 主域名
```

- **渲染与安装分离**：新增 `deploy/online/render-nginx.sh`，只做参数校验与模板替换，输出到 stdout，不写文件、不需要 root，可在本地与 CI 里重复运行；`bootstrap.sh` 调它生成到临时文件再原子替换 `/etc/nginx/conf.d/moss-prod.conf`，随后 `nginx -t`、reload。
- **模板**：`nginx.conf.in` 保持主域名站点（80 ACME + 301、443 代理）；新增 `nginx.legacy.conf.in` 渲染旧域名站点（80 ACME + 301、443 证书 + 301）。两者的占位符由渲染脚本替换，`map $http_upgrade` 只在主模板里出现一次。
- **证书**：仍由 acme.sh 在主机上按域名签发，bootstrap 只消费路径；主域名用 `MOSS_TLS_CERT/KEY`，旧域名用 `MOSS_TLS_LEGACY_CERT/KEY`。不引入自动签发。bootstrap 在装配前用 `openssl x509 -checkhost` 校验证书覆盖对应域名（openssl 不支持该参数时跳过并显式提示），并拒绝 `/etc/nginx/conf.d` 与 `/etc/nginx/sites-enabled` 下其它声明同名 `server_name` 的文件。
- **基址单一来源**：旧域名不参与 `MOSS_PORTAL_BASE_URL`，也不进入会话；它只是 HTTP 层的跳转。

## 数据模型

无表、无实体、无迁移。配置只有环境变量与生成文件：

| 位置 | 内容 | 归属 |
|---|---|---|
| `/etc/moss/prod/portal.env` | 应用环境变量（基址、OIDC 回调等） | 流水线渲染 |
| `/etc/nginx/conf.d/moss-prod.conf` | 主域名 + 旧域名站点 | bootstrap 生成 |
| `/etc/moss/tls-skillmaster/`、`/etc/moss/tls/` | 主域名与旧域名证书（目录名当前分别按主域名布局与旧域名布局固定） | acme.sh 安装 |

## 接口

### 环境变量（`deploy/online/bootstrap.sh`）

| 变量 | 必填 | 默认 | 含义与校验 |
|---|---|---|---|
| `MOSS_PROD_DOMAIN` | 否 | `moss.skillmasterai.com` | 主域名；按 DNS label 校验（1–63 字符、首尾非连字符），不能与旧域名相同 |
| `MOSS_PROD_LEGACY_DOMAINS` | 否 | 空 | 逗号分隔的旧域名；v21 允许 0 或 1 个，>1、多行或空项直接报错 |
| `MOSS_PROD_PORT` | 否 | `18700` | 反代端口；1..65535，前导零按十进制归一（与流水线的 `$((10#$PORT))` 一致） |
| `MOSS_TLS_CERT` / `MOSS_TLS_KEY` | 否 | `/etc/moss/tls-skillmaster/fullchain.pem`、`.../privkey.pem` | 主域名证书对；绝对路径、不含空白；bootstrap 要求可读且用 `-checkhost` 覆盖主域名 |
| `MOSS_TLS_LEGACY_CERT` / `MOSS_TLS_LEGACY_KEY` | 有旧域名时必填 | 空 | 旧域名证书对；同样校验可读、路径与域名覆盖 |
| `MOSS_ALLOW_DROP_LEGACY` | 否 | 空 | 设为 `1` 才允许本次渲染移除现有 `moss-prod.conf` 里的 `server_name`；否则 bootstrap 以 exit 1 拒绝（`check-nginx-domains.sh` 判定） |

错误行为：渲染参数非法时 `render-nginx.sh` 以 exit 2 退出，stderr 点名变量，stdout 不产出配置；`bootstrap.sh` 自己的检查（域名、端口、证书、冲突站点、现有旧域名会被移除）以 exit 1 退出。两条路径都不改动现有 nginx 配置、不 reload；`nginx -t` 拒绝新配置时恢复上一份 `moss-prod.conf` 再退出。确需移除旧域名时显式设 `MOSS_ALLOW_DROP_LEGACY=1`；裸跑 bootstrap 不会被允许静默删掉现有站点。

### 生成的 nginx 行为

| 域名 | 端口 | 行为 |
|---|---|---|
| 主域名 | 80 | `/.well-known/acme-challenge/` 走 `/var/www/letsencrypt`；其余 301 到 `https://$host$request_uri` |
| 主域名 | 443 | TLS（`MOSS_TLS_CERT/KEY`）→ `proxy_pass http://127.0.0.1:<PORT>`，保留现有 headers、`proxy_read_timeout 3600s`、`proxy_buffering off`、HSTS、gzip |
| 旧域名 | 80 | ACME challenge；其余 301 到 `https://<主域名>$request_uri` |
| 旧域名 | 443 | TLS（`MOSS_TLS_LEGACY_CERT/KEY`）→ 301 到 `https://<主域名>$request_uri`；不代理、不加 HSTS |

`render-nginx.sh` 的契约是「给定环境变量，输出确定的配置文本」：同一输入两次输出逐字节相同；不读取 /etc、不调用 nginx。

### 对外面

- 用户面：主域名可用；旧域名除 80 的 ACME challenge 外，任何路径都 301 到主域名同名路径（含查询串）。境内公网访问旧域名仍可能先被阿里云阻断，验证要在主机上用 `--resolve <域名>:443:127.0.0.1` 做。
- GT：`GT_MOSS_REDIRECT_URIS` 同时保留旧、新回调；Moss 只发新回调。
- 运维面：`deploy/online/README.md` 的「域名切换 / 回切」清单。

## 分期

单期交付，一次 PR：

1. 渲染脚本 + 旧域名模板 + bootstrap 接入（含默认值变更）。
2. README 切换/回切清单与证书步骤。
3. v21 三份文档 + ADR 0024。
4. 渲染行为与角色守卫的离线测试（`deploy/online/test-render-nginx.sh`、`deploy/online/check-nginx-domains.sh`），并接入 CI。

上线动作（所有者/运维，不在 PR 内自动执行）：在主机上从与部署同 commit 的 checkout 先备份并移走手写的 `moss-skillmaster.conf` → 重跑 bootstrap（带主/旧域名与证书；残留同名站点会被拒绝，失败时把备份移回）→ 改 `production` Environment 的 `PROD_BASE_URL` 并 dispatch 部署（`deploy.sh` 会拒绝 nginx 与 incoming `portal.env` 不一致）→ `sudo nginx -t` → 验证 301/302 → 浏览器登录。bootstrap 必须先于部署：反向顺序会被 `require_nginx_matches` 拒绝；若本版还改了 `bootstrap.sh`，主机的旧脚本副本也会被 sha256 门禁拦下。

## 开放问题

1. **Q1**：旧域名是否也加 HSTS？当前倾向：不加。旧域名最终会退役或回切，HSTS 只会把浏览器锁在旧域名上，没有收益。
2. **Q2**：将来需要第二个旧域名怎么办？当前倾向：v21 只支持一个；需要时把 `MOSS_TLS_LEGACY_CERT/KEY` 扩展成 `domain=cert:key` 列表，渲染脚本按序生成多个 server 块。
3. **Q3**：`online-deploy.yml` 里 `BASE_URL` 的兜底默认值要不要一起改成新域名？当前倾向：不改。生产已显式设置 `PROD_BASE_URL`，兜底值只在变量缺失时生效，改动只会扩大本次 PR 的面。残余风险：`production` Environment 的 `PROD_BASE_URL` 一旦丢失，流水线会静默回落到当前被阻断的旧域名；运行手册把该变量列为切换/回切的首要检查项。
