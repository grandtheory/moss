# Moss 门户 · 设计源

- 状态：M1 设计源 v0.3（2026-12-05），**主色已确认：深苔绿 `#1E6B4A`**；界面与产品文案已锁定，见 [../interface.md](../interface.md)
- 权威：`portal.html` 是静态预览与 token 源；生产模板在 `core/portal/src/main/resources/templates/portal/`，用同一套 token 与文案。两者是“源 + 实现”的关系，不承诺零复制；改 token/文案时人工同步两处（当前没有自动校验）。
- 参考：SkillMaster 的设计权威也是代码（React 源 + 构建件），但它需要“设计件 → 前端”的复制；Moss M1 页面少，用静态预览 + Thymeleaf 模板，不为 M1 引入前端构建链（见 SkillMaster ADR 0076/0121 的取舍）。

## 主色（已确认 2026-12-05）

选的是“深苔绿 + 中性底”：保留名字自带的绿色联想，但不再让整页发绿；绿色只出现在品牌栏、主按钮、就绪状态与焦点环。

| 用途 | 浅色 | 深色 |
|---|---|---|
| 主色 / 品牌 | `#1E6B4A` | `#6FCF9D` |
| 主色 hover | `#2A8259` | `#8ADCAF` |
| 主色 tint | `#E3F0E8` | `#172A1F` |
| 品牌栏渐变 | `#123528` → `#1B5640` | `#0F2A1D` → `#17452F` |
| 页面底 | `#F3F5F1` | `#0E1210` |
| 卡片面 | `#FFFFFF` | `#161A17` |
| 正文 | `#18201B` | `#E9EFEA` |
| 次要文字 | `#5C685F` | `#A0ABA2` |

对比度：主色对白底 `6.45:1`，白字对主色 `6.45:1`；深色主色对卡片面 `9.28:1`，均过 WCAG AA。

规则：

- 品牌绿不是“成功色”。M1 已出现成功/警告/失败多状态，就绪胶囊使用独立 `--success` / `--success-soft` 语义 token；颜色不能是唯一信号，胶囊始终带状态文字。
- 页面底和卡片面用中性色；不要用浅绿大面积铺底，否则会像环保/健康产品。
- 深色主题的主色要提亮成薄荷绿，不能沿用深绿，否则对比度不够。

## 文件

| 文件 | 内容 |
|---|---|
| `portal.html` | 七个状态的完整页面与 CSS tokens；`?state=entry|callback|logged-out|403|error|host-error|proxy-error` 切换 |
| 本 README | 状态、映射、动态字段与实现约束 |

## 状态

| `?state=` | 生产路由 | 说明 |
|---|---|---|
| `entry` | `/portal` | Moss 控制页：name、个人工作区、数字员工、状态、进入工作台、退出（根路径 `/` 是 DSH，不在设计状态里） |
| `callback` | `/portal/starting` | Host 启动过渡：spinner + 等待文案；OIDC 回调本身由 Spring 直接 302，不渲染页面 |
| `logged-out` | `/logged-out` | 登出后：重新登录 |
| `403` | `/403` | 无 Moss 访问权限：重新登录（联系管理员为文字指引） |
| `error` | `/error` | 平台不可达/回调失败：重试 / 退出 |
| `host-error` | `/error?from=host` | Host 启动失败：重试进入 / 退出 |
| `proxy-error` | `/error?from=proxy` | 运行中代理失败：返回工作台 / 退出 |

## 动态字段（生产替换）

| 占位 | 来源 |
|---|---|
| `林知远` / `林` | `name` claim（Grand Theory 的 `account.display_name`，即飞书名称）/ 首字；缺失时问候“你好”、账号显示“当前账号” |
| `个人工作区` | 固定文案；M1 不展示 Workspace ID |
| `Moss` | 数字员工显示名 |
| `已就绪` | Host 管理器状态（未启动 / 启动中 / 已就绪 / 启动失败 / 正在停止） |
| `公司账号 · 飞书登录` | 固定文案；不在界面出现 Grand Theory |

生产模板用 `th:text` 替换；静态预览保留 mock 值。**界面不展示 Principal / Workspace / Agent 等技术 ID；这些只进日志、审计和排查。不要新增用户名/密码/注册/找回字段。**

## 实现约束

- CSS tokens 在 `portal.html` 顶部；生产拆成 `portal.css`，token 名不变。
- 页面壳（品牌栏 + 内容区）是共享 fragment；七个状态复用同一壳。
- 根路径 `/` 直接是 stock DSH，不属于 Moss 设计状态；Moss 页面从 `/portal` 开始。
- 主题：`prefers-color-scheme` 亮/暗；品牌栏始终深绿。
- 预览条 `.preview` 只在设计文件里；生产页面删除。
- 预览里的「进入工作台」「退出」等按钮是占位；生产模板用带 CSRF 的 `POST` 表单（`/portal/enter`、`/logout`）。
- 无外部图片；logo 是内联 SVG。
- 根路径的未知 URL 会反代给 stock DSH，由其返回 404；Moss 侧主动产生的 4xx/5xx（含 `/portal` 等自有路径）才渲染 `/error` 的“页面没有找到”/“服务暂时不可用”。不新增设计面。
- 无障碍：焦点可见、按钮是 `<button>`/`<a>`、错误不是只靠颜色表达。

## 评审截图

评审截图不随仓库入库；实现后从运行中的 BFF 生成，证据放 `../evidence/`。
