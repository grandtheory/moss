# 0024 · 备案阻断下的备用域名与旧域名 301

- 状态：已接受（2026-12-12）
- 相关：[v21 需求](../versions/v21-domain-fallback/prd.md)、[v21 技术设计](../versions/v21-domain-fallback/technical-design.md)、[v21 测试方案](../versions/v21-domain-fallback/test-plan.md)、[v12 上线部署](../versions/v12-online-deploy/technical-design.md)、[ADR 0010](0010-staging-is-an-isolated-preview-instance.md)（预发 8443 回退）

## 背景

2026-12-12 起，从国内访问 `moss.grandtheory.cn` 大面积失败：HTTP 80 间歇返回阿里云「Non-compliance ICP Filing」403 阻断页，HTTPS 443 握手完成后被注入 RST；服务器本机与其境外出口访问正常。根因是 `grandtheory.cn` 的 ICP 备案不合规，阿里云在公网入口按备案要求阻断，与服务、证书、应用无关。

备案是所有者线下流程，周期不可控，而工作台需要立即可用。`skillmasterai.com` 已完成备案，`moss.skillmasterai.com` 的 DNS 已指向生产主机。v11 的 [ADR 0010](0010-staging-is-an-isolated-preview-instance.md) 只为预发留过 8443 回退，生产没有对应预案。

## 决定

1. **生产主域名切到已备案域名**：`https://moss.skillmasterai.com` 作为唯一对外基址；`PROD_BASE_URL`、`MOSS_PORTAL_BASE_URL`、`MOSS_OIDC_REDIRECT_URI` 都由它派生。
2. **旧域名保留但只做跳转**：`moss.grandtheory.cn` 在 80 上除 ACME challenge 外 301、443 上 301 到主域名，不再作为第二个入口，也不引入第二份 base URL。
3. **GT 回调新旧并存**：身份服务的 Moss 客户端允许列表同时登记 `https://moss.grandtheory.cn/login/oauth2/code/grandtheory` 与 `https://moss.skillmasterai.com/login/oauth2/code/grandtheory`。回切只改变量，不需要改代码。
4. **bootstrap 认识主域名与旧域名**：模板按「主域名 + 至多一个旧域名」渲染，两个域名各用自己签发的证书；旧域名证书由 acme.sh 单独签发。
5. **默认值跟随现状且成对**：`MOSS_PROD_DOMAIN` 默认改为 `moss.skillmasterai.com`，主证书默认路径同步改为 `/etc/moss/tls-skillmaster/`，避免有人不带环境变量重跑 bootstrap 时把主域名改回被阻断的旧域名、或把旧域名证书装到新域名上；bootstrap 还会用 `openssl -checkhost` 拒绝不覆盖主域名的证书。旧域名用 `MOSS_PROD_LEGACY_DOMAINS` 显式给出。现有 `moss-prod.conf` 里的 `server_name` 不在本次参数内时，bootstrap 直接拒绝（需显式传当前角色，或设 `MOSS_ALLOW_DROP_LEGACY=1` 才允许移除），避免裸跑静默丢掉旧域名 301。

## 被否掉的方案

- **同一个 portal 支持多个 base URL（按请求 Host 动态取）**：会动 `core/portal` 的 `MOSS_PORTAL_BASE_URL` 使用点（代理改写、WebSocket Origin、Cookie 等），且两个域名的会话互不相通，收益只是让旧域名继续独立服务；当前需求不需要。
- **为旧域名再起一份 portal 实例**：多一份进程、存储与会话，且备案恢复后还要退役，成本高于 301。
- **只保留旧域名、等备案**：工作台在备案完成前不可用，不可接受。
- **临时改用 8443 端口**：只解决预发的历史场景；生产 URL 带端口会破坏 OAuth 回调与用户书签，且证书/防火墙都要额外开口。

## 后果

- 从旧域名进入的用户会在收到 301 后落到主域名，旧域名的会话 Cookie 不迁移，需要重新登录一次。
- 旧域名仍可能先被阿里云阻断，301 不保证送达；对外通报应以主域名为准，验证 301 要在主机上用 `--resolve` 做。
- 备案恢复后，按运行手册把 `production` Environment 的 `PROD_BASE_URL` 改回 `moss.grandtheory.cn`、以旧域名为主重跑 bootstrap，再重跑部署即可回切；旧域名的 nginx 配置由 bootstrap 按角色重新生成。
- GT 的允许列表长期保留两个回调；若将来退役旧域名，需要同步删除旧回调并重部署身份服务。
