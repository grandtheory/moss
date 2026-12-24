# 0033 · 网页出口与搜索：策略代理 + 单一搜索 provider

- 状态：接受（2026-12-14）
- 日期：2026-12-14
- 关联：[v31 需求](../versions/v31-web-egress-search/prd.md)、[v31 技术设计](../versions/v31-web-egress-search/technical-design.md)、[0001](0001-security-boundary.md)、[v12 技术设计](../versions/v12-online-deploy/technical-design.md)、[0031](0031-skillmaster-personal-skills-with-plugin-compat.md)

## 背景

生产 Host 的 `web_fetch` 是直连：x.com、Anthropic、Reddit 等站点超时；`web_search` 在 Moss 的组合里没有启用，模型只能抓 Bing 页面。此前在主机上手工装了 mihomo + IPRoyal 住宅代理，并用 systemd drop-in 注入 `HTTPS_PROXY`，但这是主机本地状态，重建主机或换部署方式就丢失。

同时评估了搜索后端：火山引擎联网搜索已有可用 key（500 次/月免费，实测 0.7s）、博查、智谱、百度、MiMo 原生搜索、Tavily、Brave、Exa、SerpAPI、Jina。Moss 需要的是“一个模型工具、覆盖中英文、维护成本低”的搜索能力，而不是多供应商聚合平台。

## 决定

1. **出口是策略代理，不是“所有链接都走住宅”。** 生产由 CI/CD 管理的 mihomo 提供 `127.0.0.1:7890`：`GEOSITE,cn` 与指定国内域名直连，其余走 IPRoyal 住宅代理（到网关用 TLS，避免明文 CONNECT 被 reset）。Host 通过 `HTTP(S)_PROXY` 使用它，模型不选择线路。
2. **搜索只接一个后端：火山引擎联网搜索。** 新增 `moss-web-search` 插件，向 DSH `ctx.web` 注册 `moss` search provider；打开 `web_search`；返回来源，不生成答案。
3. **密钥与配置进 CI/CD。** `PROD_RESIDENTIAL_PROXY`、`PROD_WEB_SEARCH_KEY` 放 GitHub `production` Environment；部署时渲染 `egress.conf` 与 mihomo 配置；不再依赖手工 drop-in。
4. **provider 内部留 backend 接口。** 将来加 Brave/Tavily 只加内部后备，不新增模型工具、不改提示词。

## 理由

- **策略代理**：全量走住宅会让国内请求变慢、变贵，并且住宅 IP 在国内站点上更容易触发风控；模型 API（`api.xiaomimimo.com`）和内部服务必须直连。mihomo 的规则模式正好表达这个边界。
- **TLS 代理形式**：实测 `http://geo.iproyal.com:12321` 对 google/x/reddit 的连接被 reset；`https://` 形式全部 200。明文 CONNECT 的目标可被识别，必须让到代理网关这一段走 TLS。
- **火山单一后端**：已有 key；中英文实测都能命中官方源（Anthropic、OpenAI、Fortune、MiMo 文档）；500 次/月免费、默认 5 QPS、约 ¥0.03/次；调用是原始来源，不带模型生成，比 MiMo 搜索更便宜、更快。
- **被否掉的选项**：MiMo 原生搜索需控制台开插件且每次带模型 token；Brave/Tavily 是第二个供应商，等真实覆盖缺口出现再加；博查/智谱/百度可作后备，但不必现在引入；SearXNG 自建要维护引擎和反爬；Google CSE 已停新用户、2027 关停；Bing Search API 已退役。
- **不做 Tier D**：知乎/小红书这类登录型站点需要浏览器和登录态，通用代理无法解决，留给专门 Skill。

## 后果

- 依赖 IPRoyal 的可用性与住宅流量成本；mihomo/geosite 版本要随 PR 更新。
- 搜索依赖火山配额（500 次/月、5 QPS）；额度耗尽时返回带稳定错误码前缀的可读错误，不静默降级。
- 单搜索供应商是可用性风险；provider 接口已留，后续加后备不改工具。
- 回滚到旧 release 时，mihomo 与新 `egress.conf` 仍保留（部署脚本不会删除它们）；旧 jar 不感知，但代理仍生效。
- 密钥轮换要同时更新 GitHub `production` 的 `PROD_WEB_SEARCH_KEY` 与供应商控制台；SkillMaster 里的个人 secret「联网搜索Key」与该部署 key 是两份，需在轮换时一起处理。
