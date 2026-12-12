# v21 生产域名兜底 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 主/旧域名的 server 块与 301 正确 | T1、T5 |
| A2 同一输入渲染两次逐字节相同 | T2 |
| A3 生产上主域名 302、旧域名 301 | T5 |
| A4 浏览器可在主域名完成 GT 登录；两个回调都不是 400 | T6 |
| A5 文档链接通过、运行手册步骤可执行、验收都有用例 | T7、T8 |
| A6 参数反转时 301 方向正确 | T3、T8 |
| A7 非法参数 exit 2、stderr 点名变量、stdout 无配置 | T4；守卫拒绝丢站点由 T9 |

## 用例

### T1 · 渲染主域名 + 旧域名

- 前置：仓库 checkout；`bash`；无需 root、无需证书文件。
- 步骤：
  ```bash
  MOSS_PROD_DOMAIN=moss.example.com \
  MOSS_PROD_LEGACY_DOMAINS=old.example.com \
  MOSS_TLS_CERT=/tmp/cert.pem MOSS_TLS_KEY=/tmp/key.pem \
  MOSS_TLS_LEGACY_CERT=/tmp/legacy-cert.pem MOSS_TLS_LEGACY_KEY=/tmp/legacy-key.pem \
  bash deploy/online/render-nginx.sh > /tmp/out.conf
  ```
- 期望：退出 0；`/tmp/out.conf` 中
  - 主域名 443 块含 `proxy_pass http://127.0.0.1:18700`、`ssl_certificate /tmp/cert.pem`；
  - 旧域名 80 与 443 块都含 `return 301 https://moss.example.com$request_uri`；
  - 旧域名 443 块含 `ssl_certificate /tmp/legacy-cert.pem`，且不含 `proxy_pass`；
  - `map $http_upgrade` 只出现一次。

### T2 · 渲染幂等

- 前置：同 T1。
- 步骤：同一组环境变量连续渲染两次到 `/tmp/a.conf`、`/tmp/b.conf`，`cmp /tmp/a.conf /tmp/b.conf`。
- 期望：`cmp` 退出 0，无输出。

### T3 · 参数反转

- 前置：同 T1。
- 步骤：把主域名设为 `old.example.com`、旧域名设为 `moss.example.com`，证书路径对调后渲染。
- 期望：301 目标变成 `https://old.example.com$request_uri`；主域名块仍是 `proxy_pass`。

### T4 · 非法输入被拒绝

- 前置：同 T1。
- 步骤：分别用以下输入渲染：
  1. `MOSS_PROD_DOMAIN=Bad_Domain`；
  2. `MOSS_PROD_LEGACY_DOMAINS=a.example.com,b.example.com`（v21 只允许一个）；
  3. 有旧域名但不给 `MOSS_TLS_LEGACY_CERT/KEY`；
  4. `MOSS_PROD_LEGACY_DOMAINS` 含换行（两个名字）；
  5. `MOSS_TLS_CERT` 是含空格的路径；
  6. `MOSS_PROD_PORT=70000`。
- 期望：六种情况都 exit 2，stderr 指明具体变量，stdout 不产出配置。本用例只覆盖 `render-nginx.sh` 的直接调用；经 `bootstrap.sh` 包装时的 exit 1 由代码评审确认（bootstrap 不便于在无 root 的测试里运行）。

### T5 · 生产 nginx 行为

- 前置：已按运行手册在 `moss-prod` 重跑 bootstrap；手写的 `/etc/nginx/conf.d/moss-skillmaster.conf` 已备份并移走；nginx active。
- 步骤（旧域名的 301 在主机上用 `--resolve` 验，境内公网会先被备案阻断）：
  ```bash
  ssh root@106.15.67.224 "nginx -t && nginx -T | grep -E 'server_name|return 301'"
  curl -sSI https://moss.skillmasterai.com/ | head -2
  ssh root@106.15.67.224 "curl -sSI --resolve moss.grandtheory.cn:443:127.0.0.1 'https://moss.grandtheory.cn/path?x=1'"
  ```
- 期望：`nginx -t` syntax ok；`nginx -T` 里主域名与旧域名的 `server_name`、旧域名的 `return 301` 都在；主域名返回 `HTTP/2 302` 且 `location` 指向 `/oauth2/authorization/grandtheory`；旧域名返回 `HTTP/2 301` 且 `location: https://moss.skillmasterai.com/path?x=1`。

### T6 · 登录链路

- 前置：GT 生产已部署，`GT_MOSS_REDIRECT_URIS` 含新旧两个回调。
- 步骤：
  1. 两个回调分别向 `https://id.admin.skillmasterai.com/oauth2/authorize` 发一次（带 `client_id=moss-web`、`response_type=code`）：
     ```bash
     curl -sS -o /dev/null -w '%{http_code}\n' -G https://id.admin.skillmasterai.com/oauth2/authorize \
       --data-urlencode client_id=moss-web --data-urlencode response_type=code \
       --data-urlencode 'scope=openid profile' \
       --data-urlencode redirect_uri=https://moss.skillmasterai.com/login/oauth2/code/grandtheory
     ```
     旧回调重复一次。
  2. 浏览器打开 `https://moss.skillmasterai.com`，完成飞书登录，进入工作台。
- 期望：两次 authorize 都是 302（不是 400）；浏览器登录后能看到工作台（主会话列表可加载）。

### T7 · 文档与构建

- 前置：仓库 checkout；JDK 25、Maven 3.9+。
- 步骤：
  ```bash
  python3 scripts/check_docs.py
  bash deploy/online/test-render-nginx.sh
  mvn -B -f core/pom.xml verify
  ```
- 期望：三条都退出 0；PR 描述中的关卡清单与本文件的验收映射一致。

### T9 · 角色守卫

- 前置：同 T1。
- 步骤：
  ```bash
  tmp=$(mktemp -d)
  printf 'server {\n    server_name a.example.com b.example.com;\n}\n' > "$tmp/site.conf"
  bash deploy/online/check-nginx-domains.sh "$tmp/site.conf" a.example.com ""      # 期望 exit 3，输出 b.example.com
  bash deploy/online/check-nginx-domains.sh "$tmp/site.conf" a.example.com "b.example.com"  # 期望 exit 0
  bash deploy/online/check-nginx-domains.sh "$tmp/absent.conf" a.example.com       # 期望 exit 0
  ```
- 期望：未覆盖的 `server_name` 被列出并 exit 3；全部覆盖或文件不存在时 exit 0。bootstrap 在非 0 时拒绝（除非 `MOSS_ALLOW_DROP_LEGACY=1`），这条包装逻辑由代码评审确认。

### T8 · 回切清单演练（不切换生产）

- 前置：T1 的渲染入口可用。
- 步骤：按运行手册「回切」步骤，只执行参数反转的渲染与断言（T3），不执行主机 bootstrap 与变量变更；核对清单里每一步的命令在当前仓库都存在。
- 期望：T3 通过；运行手册每一步都能在原位找到命令，没有「手工改 nginx」这类不可复现步骤。

## 环境与数据

- 本机/CI：任意 Linux 或 macOS + `bash` 4+；渲染用例只用临时文件与假证书路径，不读真实证书。
- 生产验证：`ssh root@106.15.67.224`（`~/.ssh/moss-prod`），需要所有者同意的主机操作窗口；bootstrap 与 deploy 自带 `moss-prod.conf`/`portal.env` 的回滚，额外手工备份只针对要移走的手写 vhost。
- 清理：临时文件在 `/tmp`；生产上只保留生成的 `moss-prod.conf`，手写的 `moss-skillmaster.conf` 删除前先另存 `.bak`。

## 结果

环境：macOS 25.6 本机（JDK 25.0.4.1、Maven 3.9.16、无 Docker），工作区 `/Users/lijinzhao/Developer/moss-v21-domain-fallback`，日期 2026-12-12。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `bash deploy/online/test-render-nginx.sh` → `render-nginx tests passed`；断言覆盖主/旧 server 块、ACME location、两条 legacy 301、legacy 不代理、`map` 只出现一次 |
| T2 | 通过 | 同一脚本内 `cmp` 比较两次渲染产物，无差异 |
| T3 | 通过 | 同一脚本的反转用例：301 目标随主/旧角色对调 |
| T4 | 通过 | 同一脚本的 6 个非法输入（含端口越界）：均 exit 2、stderr 非空、stdout 为空 |
| T5 | 通过 | 2026-12-12 生产 bootstrap 重跑（merge `5da7c61`）：`nginx -t` 通过，`nginx -T` 含主/旧域名与旧域名 `return 301`；`moss-online-host-check.sh` 全 ok（含两张证书覆盖）；新域名公网 302；旧域名在主机上 `--resolve` 返回 301 到主域名 |
| T6 | 通过 | 2026-12-12 新旧两个 `redirect_uri` 请求 `authorize` 均为 302；所有者浏览器在 `https://moss.skillmasterai.com` 完成飞书登录并进入工作台 |
| T7 | 通过（PG 未执行） | `check_docs.py` 退出 0；`test-render-nginx.sh` 通过；`mvn -B -ntp -f core/pom.xml verify` BUILD SUCCESS，78 tests；本机无 Docker，Postgres 用例 3 skipped |
| T8 | 通过 | 运行手册的切换/回切步骤已补齐命令与期望；反转渲染由 T3 覆盖 |
| T9 | 通过 | `test-render-nginx.sh` 内的守卫用例：未覆盖 exit 3 并输出名字、全覆盖 exit 0、缺文件 exit 0 |

## 已知问题

- portal 在 2026-12-12 15:13 后对任何请求无响应，15:24 重启恢复；与域名无关，单独立 bug 跟踪，不在本单元范围内。
