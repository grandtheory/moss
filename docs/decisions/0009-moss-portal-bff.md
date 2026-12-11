# 0009 · Moss 门户：Grand Theory OIDC + 同 JVM BFF

- 状态：已接受（所有者确认，2026-12-05）；决策 4 的默认空闲回收由 [v18](../versions/v18-host-recovery/prd.md) 调整为 8 小时
- 日期：2026-12-05
- 关联：[ADR 0001](0001-security-boundary.md)、[ADR 0002](0002-identity-mapping.md)、[ADR 0008](0008-dsh-web-host.md)、[v10 技术设计](../versions/v10-moss-portal/technical-design.md)
- 上游：Grand Theory 的 [ADR 0001](https://github.com/grandtheory/grandtheory/blob/main/docs/decisions/0001-three-systems-and-platform-boundary.md)、[ADR 0002](https://github.com/grandtheory/grandtheory/blob/main/docs/decisions/0002-one-principal-model-two-credential-types.md)

## 背景

v10 要让员工通过公司身份进入 Moss，而不是使用 `moss web` 打印的 launch-token URL。公司已有 Grand Theory：飞书登录、账号投影、系统/角色/授权、OIDC/JWKS；SkillMaster 已在用。Moss 需要一个浏览器入口、会话、`sub → Principal` 映射和到 Principal Host 的反代。

可选方案：

- **A**：Moss 直连飞书 OAuth，自己做用户投影、准入、角色、停用与审计。
- **B**：Moss 只做 Grand Theory 的 OIDC client；BFF、Control、Host 管理器放在一个 JVM。
- **C**：独立部署 Moss BFF 服务，再连 Control/Host。

## 决定

采用 **B**：

1. **身份只来自 Grand Theory**。Moss 不接飞书 OAuth，不建员工账号/密码/注册/找回；不提供第二条身份路径。Grand Theory 在登录链路中是服务端 302，不渲染页面。
2. **一个 JVM**。新增 `core/portal`（Spring Boot）承载 BFF + Host 管理器；Host 仍是按 Principal 启动的 Node 子进程。不单独部署 Moss BFF。
3. **Principal 映射**：`provider=grandtheory`、`externalId=sub`；首次登录 `TenancyService.resolve` provision，之后复用。M1 只允许一个测试 `sub`，并要求 access token 带 `moss` 角色。
4. **Host 生命周期**：一个 Principal 一个 Host；懒启动、空闲 30 分钟回收（v18 起默认改为 8 小时，见 [v18 需求](../versions/v18-host-recovery/prd.md)；30 分钟为 v10/v12 历史值）；登出只清浏览器会话，不停 Host。
5. **反代**：DSH UI 挂在 Moss 根路径 `/`，BFF 内部经 `/workbench/` 前缀剥除后转发到 Host `/`；DSH launch token/Cookie 只在服务端，浏览器只持有 Moss 会话 Cookie。
6. **会话**：24h 空闲 / 7d 绝对；M1 内存会话，重启后重登；access token 10m / refresh 8h 静默刷新。

## 理由

- Grand Theory 已经承担了飞书登录、身份投影、系统准入、角色、停用与审计；直连飞书会把这一切搬进 Moss，Moss 的代码和运维面反而更大。
- 直连飞书不会减少用户可见页面：无论走 Grand Theory 还是直连，用户看到的都是“飞书 → Moss”；Grand Theory 没有 consent 页，`/oauth2/authorize` 无会话时直接跳飞书。它只省一次服务端跳转和一个依赖。
- Grand Theory 是公司共享基础设施，不是为 Moss 新起的服务；Moss 的边际成本是一个 OIDC client。
- 独立 BFF 服务（C）多一个部署单元、端口、健康检查和网络边界；M1 只有 1–5 人，单 JVM 足够。BFF 与 Control 共享 `MossAssembly`，拆开反而重复装配。
- Spring Boot + Thymeleaf 让静态设计源与生产模板共用同一套 token/文案（不承诺零复制）；不引入 React 构建链。

## 后果

- 需要在 Grand Theory 增加 `moss-web` client（授权码 + PKCE、无 consent、`aud=moss`、refresh 8h）；跨仓改动是 v10 前置。
- 新增 `core/portal` 模块与 `portal_events`（V6）；属于新的 Web 入口与持久化面。
- M1 仍与 Host 同 UID、`MOSS_PORTAL_FILE_ISOLATION=off`（或 `moss.portal.storage.file-isolation=off`），不能当生产隔离；多 Principal/per-Principal UID 留给 M2。
- Moss 登出 ≠ Grand Theory 登出；下次进 Moss 可能仍免飞书。
- Grand Theory 不可用时 Moss 登录不可用；这是集中 IdP 的可用性代价，不用复制身份系统来规避。
- M1 会话/Host 在 JVM 重启后消失，用户重登；持久化留 M2/生产。

## 被否方案

- **A 直连飞书**：技术上可行，但 Moss 要自建用户投影、准入/角色、停用撤销、登录审计与未来 Agent 主体；与 SkillMaster 身份割裂；和公司“一个 Principal 模型”冲突。
- **C 独立 BFF 服务**：增加部署单元与网络边界；M1 成本不划算；后续需要横向扩展或独立发布时再拆。
