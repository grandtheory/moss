# v3 PG 持久化 · 测试方案

- 状态：测试方案已确认并执行（2026-11-30）

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 schema | T1 |
| A2 store 契约 | T2、T3、T4 |
| A3 并发首次进入 | T5 |
| A4 重启恢复 | T6、T7 |
| A5 UID | T8 |
| A6 内存回退 | T9、T10 |
| A7 迁移幂等 | T11 |
| A8 无凭据入库 | T12 |
| A9 跨渠道身份 | T13 |
| A10 身份冲突 | T14、T15 |

## 用例

### T1 · 空库迁移

- 前置：Testcontainers 起空 PostgreSQL 16；Flyway 尚未运行。
- 步骤：打开 `PostgresDatabase`（内部执行 migrate）；查 `information_schema.tables`、
  唯一索引与 `pg_constraint`。
- 期望：六张表都存在；`principal_identities` 主键列顺序为
  `(tenant_id, provider, external_id)`；`sessions_one_open` 的谓词含
  `status <> 'ENDED'`、`agents_one_main` 的谓词含 `kind = 'MAIN'`；`sessions` 有两个
  复合外键与 `sessions_ended_at` 约束；`principal_uid_seq` 存在。

### T2 · store 契约（内存与 PG 各跑一遍）

- 前置：内存 stores；或 PG 容器 + 迁移完成。
- 步骤：`StoreContractTest` 基类定义同一套写读，`MemoryStoreContractTest` 与
  `PostgresStoreContractTest` 各继承跑一遍：身份写读/重复绑定；workspace 与 agent 的
  归属查找和唯一性；session 的 `findOrCreate`/`touch`/`ENDED` 后不可复活。
- 期望：两边返回的字段、列表内容与空态一致；重复写入不产生第二行；同一 principal/
  workspace/agent id 换租户保存被拒绝且原行不变；`ENDED` 会话不会被 `touch` 或
  `save(ACTIVE)` 复活。

### T3 · 会话的 findOrCreate

- 前置：已有一个 Principal/Workspace/Agent。
- 步骤：用两个不同的候选 sessionId，对同一 scope 依次调用 `findOrCreate`（并发收敛
  由 T5 覆盖）；再把会话置为 `ENDED`，再次 `findOrCreate`。
- 期望：前两次返回同一个 sessionId；`ENDED` 后返回新的未结束会话；`ENDED` 会话不能
  被 `touch` 或 `save(ACTIVE)` 复活（`ended_at` 的非空由 T1 的 `sessions_ended_at`
  约束保证）。

### T4 · 租户 ensure 幂等

- 前置：空库。
- 步骤：两次 `tenants.ensure` 同一租户，名称不同。
- 期望：只有一行，名称保持第一次写入；`find` 返回该行。

### T5 · 并发首次进入

- 前置：PG 容器；租户已 ensure。
- 步骤：16 个线程用同一个 `(tenant, cli, acct_race)` 同时调用
  `TenancyService.enter`，用 barrier 对齐。
- 期望：全部返回同一个 Principal id；库中 human Principal=1、identity=1、
  Workspace=1、Agent=1、未结束 Session=1。

### T6 · 跨组装根重启恢复（脚本化 DSH）

- 前置：PG 容器；临时存储根；`FakeDshMain` 新增 `recall` 场景：首轮把
  “记住”的数字写入 workspace 的 `recall.txt`，后续轮读出并返回。
- 步骤：组装根 A：ensure 租户、enter、跑一轮“记住数字 4242”；关闭 A 的连接池。
  组装根 B：同一数据库与存储根，重新打开、同一身份 enter、跑第二轮“刚才的数字”。
- 期望：两轮 Principal id、Workspace id、Session id 相同；第二轮正文为 `4242`。

### T7 · 真实 DSH 重启恢复（人工）

- 前置：本机 PG（容器或服务）、真实 DSH、`XIAOMI_API_KEY`。
- 步骤：CLI 进程 A 跑“记住数字 4242”；退出；进程 B 用同一账号再跑“刚才的数字”。
- 期望：B 答出 `4242`；两次输出的 Session id 相同。证据附 PR。

### T8 · UID 跨重启

- 前置：PG 容器。
- 步骤：第一次打开：ensure 租户、分配 1 个 UID 并创建 Principal、再分配 2 个；关闭
  连接池。第二次打开：读回该 Principal，再分配 3 个；另起用例把已用 UID 插入第二个
  Principal。
- 期望：六个 UID 互不相同且 >0；读回的 `os_uid` 与首次分配相同；重复插入被唯一约束拒绝。

### T9 · 全量回归

- 前置：无。
- 步骤：`mvn -B -f core/pom.xml verify`。
- 期望：合计 108 个测试全绿（domain 14 + harness 94，含 14 个 PG 用例）；
  `ArchitectureTest` 通过。无 Docker 时 PG 用例跳过，其余 94 个（domain 14 + harness 80）仍须全绿。
  CI 另有一步解析 surefire 报告，确认 Postgres 用例确实执行且没有 skipped。

### T10 · CLI 内存回退

- 前置：不提供任何数据库配置。
- 步骤：`MossHarness` 跑一轮脚本化 DSH。
- 期望：退出 0；没有尝试连接 PG；行为与 v2 一致。

### T11 · 迁移幂等

- 前置：同一容器已有 V1。
- 步骤：关闭再打开 `PostgresDatabase` 两次。
- 期望：不抛错；`flyway_schema_history` 只有一条 V1 成功记录。

### T12 · 凭据扫描

- 前置：工作区含全部改动。
- 步骤：`git grep` 搜索 `postgres://`、密码赋值与连接串模式；人工看
  `MossHarness` 的参数日志。
- 期望：仓库无凭据；密码只从参数/环境读取，不出现在日志与异常消息里。

### T13 · 跨渠道身份

- 前置：PG（`PostgresConcurrencyTest#samePrincipalEntersThroughTwoProviders`）。
- 步骤：用 `(cli, acct_cross)` 进入；给同一 Principal 绑定
  `(feishu, on_cross)`；分别用两个身份 `enter`。
- 期望：两次返回同一 Principal id；Workspace/Agent/Session id 都相同，库中不重复创建。

### T14 · 身份冲突拒绝

- 前置：Principal A 已绑定 `(feishu, on_xxx)`。
- 步骤：Principal B 尝试绑定同一身份。
- 期望：抛 `IdentityAlreadyBoundException`；身份仍属于 A；B 没有新增行。

### T15 · 同 Principal 重复绑定幂等

- 前置：Principal A 已绑定 `(feishu, on_xxx)`。
- 步骤：A 再次绑定同一身份。
- 期望：不抛错；身份表仍只有一条。

## 环境与数据

- JDK 25、Maven 3.9+。
- PG 用例：Testcontainers `postgres:16`，Docker 29+；`PostgresTestSupport` 提供一个共享静态
  容器，契约测试单独一个；不是每个用例起一个容器。测试用唯一 tenant/account，JVM 结束丢弃容器。
- 本机用 Colima 时需 `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock`；
  拉不到 Ryuk 镜像时加 `TESTCONTAINERS_RYUK_DISABLED=true`。CI 用默认 socket 与 Ryuk。
- 本机没有 Docker 时 PG 用例标记为未执行，不冒充通过；CI 的 `ubuntu-latest`
  自带 Docker，是 PG 用例的权威结果。
- 内存用例不依赖 Docker。
- 真实 DSH 用例只在有 key 的机器人工执行，证据附 PR，不进 CI。
- `FakeDshMain` 的 `recall` 场景只用于 T6，不改变现有场景。

## 结果

2026-11-30 本机（Colima Docker + `postgres:16`）：

- `mvn -B -f core/pom.xml verify`：domain 14 + harness 94 = **108 个全绿**。
- 14 个 PG 用例全过：迁移/索引/约束/幂等/租户 ensure（T1、T4、T11）、store 契约
  （含 Principal 列表、空态与跨租户同 id 拒绝）与会话 findOrCreate（T2、T3）、
  并发首次进入与跨渠道身份（T5、T13）、UID 跨重启唯一且稳定（T8）、身份冲突与幂等
  （T14、T15）、跨组装根重启恢复（T6）。
- A8 另有 `PostgresSettingsTest`：带凭据的 JDBC URL 被拒绝，`toString` 不泄露密码。
- T9、T10 由全量 `mvn verify` 与 `MossHarnessTest` 覆盖；新增“数据库参数不完整时
  拒绝启动”用例，覆盖部分配置不再静默回退内存。
- T7 真实 DSH + PG：**通过**。2026-11-30 本机 PostgreSQL 16 + 真 DSH 0.2.3-alpha.2，
  两个独立 JVM 用同一账号：第一轮输出 `OK`，第二轮输出 `4242`；PG 中只有一条
  `ACTIVE` 会话，两轮 session id 相同。证据在提 PR 时写入 PR 描述。
- T12 凭据扫描：`git grep` 未发现连接串或密码字面量；连接参数从 CLI 参数或
  `MOSS_DB_*` 环境变量读取，密码不出现在 `toString` 与异常消息里。

## 已知问题

- 用 `--db-password` 传密码会进入进程列表；生产部署应改用 `MOSS_DB_PASSWORD`。
- 内存回退模式不提供跨进程 UID 唯一与重启恢复（设计边界；v4 文件隔离前不承诺）。
- DSH 会话正文仍在 JSONL，PG 只存元数据；Turn 账本与事件未实现。
- 租户只做启动时自动 `ensure`，没有租户/Principal 管理 API。
