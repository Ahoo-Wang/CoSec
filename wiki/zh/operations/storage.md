---
title: "存储与缓存"
description: "平台文档、应用文档和租户文档存在哪里，实例如何读取它们，Redis 故障时会怎样，以及如何发布和回滚。"
---

# 存储与缓存 {#storage-and-caching}

面向在生产环境运行 CoSec 的运维人员。本指南说明授权文档存放在哪里、CoSec 使用的每个 Redis 键、各实例如何读取和缓存
文档、Redis 不可用时的行为，以及如何发布、版本化、回滚和恢复文档。所有 `cosec.*` 配置项及其默认值见
[配置](./configuration.md#snapshot)；文档结构与语法见[策略语言](../policies/language.md)。

## 选择存储 {#choosing-a-store}

每次决策读取三类文档：每个请求必需的平台文档，以及当前请求作用域内的应用文档和租户文档。管道通过
`SnapshotDocumentStore` 读取它们。

| 存储 | 模块 | 适用场景 |
|---|---|---|
| Redis（通过 [CoCache](https://cocache.ahoo.me)） | `cosec-cocache` | 生产环境。多实例共享同一份文档，控制面可在运行时发布变更。本页其余部分均针对此存储。 |
| `InMemorySnapshotDocumentStore` | `cosec-spi` | 测试与本地开发。未引入 `cosec-cocache` 时由 starter 创建空存储，应用通过 `put` 写入文档。 |
| 自定义 `SnapshotDocumentStore` Bean（不引入 `cosec-cocache`） | 你的代码 | 文档存于其他后端存储。所有方法必须非阻塞返回（[扩展](../architecture/extending.md)）。 |

在写入平台文档之前，所有请求均返回 `503` `unavailable`，且实例报告未就绪（[最初的文档](#the-first-documents)）。

## Redis {#redis}

引入 `cosec-cocache` 后，Redis 存放策略文档、控制面状态、已吊销令牌、刷新令牌族、API key（当
`cosec.api-key.store=redis`）、影子窗口报告、限流计数器和社交登录状态。每个实例通过 CoCache 保留一份进程内本地副本。

### Redis 是权威存储 {#redis-is-the-store-of-record}

文档与控制面记录背后没有数据库或回源 loader：Redis 保存着唯一一份数据，因此它们都是 CoCache `Store`。CoSec 在任何
CoCache 定制器或 `cocache.*` 配置项之上锁定并约束三条不变量（[优先级](./configuration.md#precedence)）：

- **永不过期。** 文档和控制面记录写入时不带 TTL；过期会静默删除文档并使 `DENY` 语句失效。
- **读取失败即失败。** Redis 报错绝不会降级为“文档不存在”（[Redis 不可用时](#when-redis-is-unavailable)）。
- **无法解码的值保留在 Redis 中。** 解码失败的值直接使读取失败且不会被回收（删除），以免删掉唯一副本。只能通过控制面
  或 `cosec-migrate` 写入文档（[发布文档](#publishing-documents)）。

**CoCache 定制器仍可调整的部分。** CoSec 锁定决定缓存内容的全部字段：键前缀、命名空间、键编码、编解码器、数据源、
键过滤器、条目生存期以及只读模式（[优先级](./configuration.md#precedence)）。具体而言：

- **吊销表**锁定 `unknown-read: throw`、`absent-ttl`（30 秒），并将 `read-timeout` 锁定为存储完整的
  `cocache.redis.command-timeout`（2 秒）。`local-max-age` 上限为 30 秒——通过
  `cosec.authentication.revocation.cache.local-max-age`、`cocache.*` 或定制器将其调高到 30 秒以上会导致启动失败，
  调小则允许。CoSec 的吊销读取器在认证超时（`cosec.pipeline.timeout` 的 20%，默认 1 秒）之内设有更短的单次读取预算
  （认证超时的 30%，默认 300 毫秒），因此 Redis 挂起时令牌校验按“不可读”处理，而非让所有已认证请求都返回 `503`。
- **超时的吊销读取**会继续滞留在 CoCache 的 Lettuce 客户端上，直到 `cocache.redis.command-timeout`（2 秒）。Redis
  断开连接时客户端立即拒绝命令；连接到挂起的 Redis 时待处理命令不按数量设限（堆积量约为未命中本地副本的速率 × 命令超时）。
  本地“未吊销”条目最多保留 30 秒，可避免在短时间内重复查询。
- **影子缓存**保持声明的生存期，且读取失败时抛出异常。
- **应用可调策略**仍可通过定制器和 `cocache.*` 调整：所有缓存的本地缓存容量与 `expireAfterAccess`、除快照存储与
  吊销表之外的 `local-max-age`，以及除吊销表之外的 `read-timeout`（超时后权威存储读取失败即拒绝）。
- **成员关系**不存放在 CoCache 中：每个实例将 `MembershipLoader` 的结果缓存在本地内存中，有效期为
  [`cosec.authorization.membership.ttl`](./configuration.md#authorization)。TTL 越长，丢失失效消息时已移除角色在本地
  停留的时间也越长。

### Redis 键空间 {#redis-keys}

`<s>` 为 [`cosec.key-prefix`](./configuration.md#key-prefix)（默认 `cosec`，不含 `:`），避免不同部署的前缀互相嵌套。
`<doc>` 为 `platform`、`app:<appId>` 或 `tenant:<tenantId>`（应用 id 与租户 id 均不含 `:` 与 `/`）。

| 键 | 写入方 | 内容 |
|---|---|---|
| `<s>:snapshot:<doc>` | 控制面、`cosec-migrate` | 各实例执行的文档头部：完整 JSON 文档，包含 `schema`、`revision` 与 `publishedAt` |
| `<s>:control:revision:<doc>:<digest>` | 控制面、`cosec-migrate` | 完整修订记录，按内容摘要寻址（`SHA-256:<64位十六进制>`） |
| `<s>:control:revisions:<doc>` | 控制面、`cosec-migrate` | 修订索引、已移出索引但尚未确认删除的记录，以及待收尾的前向引用记录 |
| `<s>:control:refs:<doc>:<policyId>` | 控制面、`cosec-migrate` | 反向引用 `SetStore`，成员为 `<referrer>@<revision>`（若租户自行定义了同名策略 id 则追加 `#own`）。发布时写入新增引用，收尾时仅移除前向记录，因此租户发布写入量不随引用者数量增长，迟到的移除也不会删掉新修订的成员。旧格式的非集合值会失败即拒绝，直到运行 [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) 转换并修复 |
| `<s>:control:lease:<name>` | 控制面、`cosec-migrate` | 维护租约（`reclaim:<doc>`、`reclaim-pass`、`shadow-windows`、`repair-references`）；每次写入刷新过期时间，仅在仍持有时条件删除；重入可重新获得完整时长 |
| `<s>:control:documents:all` | 控制面、`cosec-migrate` | 拥有修订的所有文档集合，供维护任务和 `repair-references` 遍历 |
| `<s>:control:changes:doc:<doc>`、`<s>:control:changes:state:<STATE>`、`<s>:control:changes:kept` | 控制面、`cosec-migrate` | 未完成变更集合：按文档存放的未完成变更 id、按非终态存放的 `<doc>#<changeId>@<digest>` 以及 `kept` 标记。写入前先加入新摘要成员，写入后移除旧记录成员（到达终态时移除文档中的变更 id），因此迟到的移除不会误删重回某状态的变更。崩溃或 CAS 冲突留下的残留成员在列出时会被忽略，变更终态后立即清理，否则在满一轮回收（1 小时）后清理。仅当 `kept` 存在且 `<s>:control:list:open-changes` 不存在时才受信任；否则暂停回收且 `GET /changes` 返回 `503` |
| `<s>:control:list:open-changes`、`<s>:control:list:documents` | 旧版控制存储 | 旧版单值文档列表与未完成变更列表。`list:documents` 存在时启动记录 `ERROR` 且 `cosecControlStoreFormat` 报告 `DOWN`；`list:open-changes` 存在时未完成变更集合不受信任。停掉旧版控制面实例后运行 `cosec-migrate repair-references` 完成转换并删除 |
| `<s>:control:apps:all` | 控制面、`cosec-migrate` | 已知应用文档列表及 `complete` 标记，供租户变更的授出分析读取（[通过控制面发布](#publishing-through-the-control-plane)） |
| `<s>:control:changes:ended:<doc>` | 控制面 | 文档已结束的变更集合（`<结束纪元毫秒>#<changeId>`），先写入成员再写记录，读取时取最晚时间戳。上限为 `cosec.control.revisions.max-count`：结束变更时不论时间长短都会清理超出上限的最早条目（含记录与成员）；回收任务会清理早于 `min-age` 且其发布修订不再保留的条目 |
| `<s>:control:change:<changeId>` | 控制面 | 变更请求记录；结束后仅在仍列于 `<s>:control:changes:ended:<doc>` 期间保留 |
| `<s>:control:stage:<doc>` | 控制面 | 文档暂存槽，记录当前正在进行影子窗口的变更 |
| `<s>:candidate:<doc>` | 控制面 | 影子窗口期间暂存的候选（窗口 id、基准修订与候选文档）；由所属变更条件删除 |
| `<s>:candidate-staged:all` | 控制面 | 暂存候选集合：成员为 `<doc>/<window>`（写候选前加入、撤回后移除）以及 `.kept` 标记，永不过期。影子任务在连续两轮发现孤立候选或已消失成员后执行撤回或清理。数据面实例每个上报间隔（[10 秒](./configuration.md#computed-not-configured)）从 Redis 读取并缓存于内存：存在 `.kept` 时仅对列表中的文档采样（无打开窗口时零影子开销）；标记缺失或列表不可读时回退到按键读取候选，绝不把不可读当作空列表。至多一个间隔的延迟只影响采样量，不会造成跨窗口混淆 |
| `<s>:shadow:report:<window>:<instance>` | 仅数据面 `<instance>` | 该实例对单个影子窗口的累计报告；每次写入覆盖上次结果，候选撤回后停止写入；TTL 8 天 |
| `<s>:shadow:reporters:<window>` | 每个数据面实例 | 上报过 `<window>` 的实例 id 集合；TTL 8 天 |
| `<s>:shadow:status:<instance>` | 每个带 `cosec-cocache` 的 CoSec 进程 | 轻量存活与版本记录（`release`、可选的已编译影子窗口 `windows`，非影子进程带 `shadows: false`）；每个窗口约增 20 字节。最后一次写入整 1 小时后过期（无抖动）：最近 1 小时有状态即为存储读方（`GET /instances`），影子窗口与 `propagation` 仅将最近 1 分钟有状态的实例视为存活。无法解码的状态不会阻断读取：按剩余 TTL 在 1 分钟内视为存活（不确认任何窗口），在键过期前计为读方 |
| `<s>:shadow:resident:<instance>` | 仅数据面 `<instance>` | 该实例常驻的文档与修订，供 `propagation` 读取（持有 16,384 个租户时约 0.4–0.9 MB）。常驻集合变化时或至少每 30 分钟先于状态写入；最后一次写入整 1 小时后过期（无抖动）；写入失败每上报间隔重试 |
| `<s>:shadow:instances:all` | 每个数据面实例 | 活跃实例索引及登记时间；启动时和每小时刷新，顺带清理超过 3 小时的条目；TTL 8 天 |
| `<s>:token:revoked:<tokenId>` | `TokenRevoker`（登出）经 `TokenStore.revoke` | 已吊销 `jti` 对应 `true`；在 `max(access, refresh) + cosec.authentication.revocation.skew + 1s` 后过期。始终通过 `TokenRevoker` 执行吊销，不要直接操作存储 |
| `<s>:token:family:<sid>` | 登录、刷新、登出 | 会话令牌族（主体、登录/结束时间、当前代数与吊销标记），每个活跃会话几百字节。TTL 取会话剩余寿命（`cosec.jwt.session.lifetime`）与刷新令牌有效期（`cosec.jwt.token-validity.refresh`，7 天）的较小值；已吊销会话保留同样时长。每个主体在单个租户内最多保留 64 个会话（第 65 个删除最早者）。正常 API 请求从不读取 |
| `<s>:token:sessions:<n>:<tenant>:<principal>` | 登录、租户切换 | 按开始时间排序的会话 id 有序集合（`<n>` 为租户 id 长度），用于强制 64 会话上限（每成员约 30 字节）；先于令牌族写入，随最长会话过期 |
| `<s>:token:subject:revoked:<n>:<tenantId>:<principalId>` | `TokenStore.revokeSubject` | 以纪元毫秒表示的 `issuedBefore`（`<n>` 为租户 id 长度）；在 `issuedBefore` 加上 `max(access, refresh) + cosec.authentication.revocation.skew + 1s` 后过期 |
| `<s>:inv:membership`（仅通道） | `CoCacheMembershipProvider.invalidate` | 广播进程内成员关系发生变更的主体帧；Redis 中不存储成员关系记录 |
| `<s>:api-key:<sha256>` | `RedisApiKeyStore` | 按 key 的 SHA-256 存放的 API key JSON（`"format": 3`）；7.x 格式的 key 在 `cosec-migrate api-keys` 转换前一律被拒绝 |
| `<s>:rate-limiter:<ruleId>:<bucket>` | Redis 限流器 | 当前与上一窗口计数的哈希；2 个窗口后过期。以客户端可控字段为键且窗口较长的规则允许客户端消耗内存（[限流](../policies/rate-limiting.md#counting-and-backends)） |
| `<s>:oauth:state:<state>` | 社交登录 | JustAuth 维护的进行中 OAuth `state`（经 `StringRedisTemplate` 阻塞写入）；TTL 3 分钟 |
| `<s>:oauth:binding:<state>` | 社交登录 | 浏览器绑定值的 SHA-256，由 `cosec-cocache` 非阻塞写入并在回调时以 `GETDEL` 一次性取走；TTL 3 分钟 |
| `<s>:oauth:binding:!count` | 社交登录 | 基于 Redis `TIME` 统计最近两个 3 分钟窗口内发起的登录次数哈希；2 个窗口后过期 |

**限制匿名社交登录占用的内存。** 任何匿名调用方都能发起社交登录，在 `noeviction` 的 Redis 中写入两个存活 3 分钟的
`oauth` 键。CoSec 将并发进行中的登录数上限设为 Redis 报告内存（启动时通过 `INFO memory` 读取一次 `maxmemory`，未配置时
回退到 `total_system_memory`）的 1/64，按每次登录 512 字节计（1 GiB Redis 最多容纳 32,768 个并发登录）。超出上限后新
发起的登录直接被拒绝且不写入任何键。若 Redis 两项都未报告，则默认上限 100,000（约 50 MB）并记录 `WARN`。建议同时在边缘对
发起登录路由限流。

- **8.x 键布局冻结。** 键派生规则、Lua 脚本字段与窗口切分（限流、会话索引、社交登录计数）、旧版裸列表格式
  （`<s>:control:list:*`）及失效通道在 8.x 内保持冻结，确保相邻次版本滚动升级时共用同一 Redis 不会冲突。未来若改变布局，
  将迁移到新的键空间。
- **前缀隔离。** 多套部署共用同一 Redis 时必须配置不同的 `cosec.key-prefix`，确保 API key、吊销记录、文档与限流计数器
  互不干扰。
- **CoCache 失效通道。** 除限流计数器、API key 和 OAuth 状态外，所有键均为 CoCache 8 条目，在条目 id 前最后一个 `:` 处
  拆分（通道模式 `{keyPrefix}inv:{namespace}`）：`<s>:inv:snapshot`、`<s>:inv:candidate`、`<s>:control:inv:revision`、
  `<s>:control:inv:refs`、`<s>:control:inv:documents`、`<s>:shadow:inv:report`、`<s>:token:inv:revoked`、
  `<s>:token:subject:inv:revoked` 与 `<s>:inv:membership`。通道与键共享前缀，因此 `<s>:control:*` 同时覆盖控制面的键和通道。
- **SetStore 失效消息。** 反向引用与文档/变更集合不保留本地副本——读取总是访问 Redis，每次增删成员都会发出一条命令并在
  `<s>:control:inv:refs` 或 `<s>:control:inv:documents` 上广播一条失效帧（仅控制面进程订阅）。

### 读取方无法识别记录格式时 {#record-formats}

大多数 Redis 记录带有 `"format": <n>`（缺省视为 format 1），让跨版本读取行为保持可预期：

- 在已知格式内，读取方忽略不认识的成员，除非其路径列在 `crit` 中（从根路径写起的必须理解成员列表，如 `root`、
  `approval.covers`）。
- 遇到不认识的 `crit` 成员或更高的格式号时，仅拒绝该条记录，既不读取也不改写，其余记录照常读取。
- 次版本在同格式内新增的可选成员在旧实例改写记录时会被丢弃；凡是忽略或丢弃后会放宽权限的成员都必须放入 `crit`，让旧实例
  直接拒绝该记录。
- 格式号仅在大版本升级时递增（8.x 内会话至多为 format 2，其余记录均为 format 1；当前 8.x 写入方均不写 `crit`）。
- 每次拒绝计入 `cosec.stored.refused`（区分 `later` 与 `malformed`）。控制面或影子窗口遇到更新版本写入的记录时返回不带
  详情的 `503`（绝非 `500`）并记录原因（[故障排查](./troubleshooting.md#a-record-a-later-version-wrote)）。决策输入始终
  保持严格校验。

| 记录 | 格式 | 不认识的成员 | 不可读的值 |
|---|---|---|---|
| 策略文档（头部与修订） | `schema: 2` | 拒绝 | 失败即拒绝（需要它的请求返回 `503`） |
| 变更请求（`control:change:<id>`） | `format: 1` | 忽略（除非在 `crit` 中） | `GET /changes/{id}` 返回 `503`；未结束期间暂停修订回收 |
| 暂存槽（`control:stage:<doc>`） | `format: 1` | 忽略（除非在 `crit` 中） | 暂存失败（`500`），直到恢复可读 |
| 修订索引（`control:revisions:<doc>`） | `format: 1` | 忽略（除非在 `crit` 中） | 发布和历史查询失败（`500`） |
| 应用列表（`control:apps:all`） | `format: 1` | 忽略（除非在 `crit` 中） | 不可信；涉及未知应用的授出必须进入审批 |
| 反向引用成员（`control:refs:*`） | 成员语法 | 拒绝 | 集合不可读，依赖它的检查失败即拒绝 |
| 暂存列表成员（`candidate-staged:all`） | 成员语法 | 跳过 | 跳过 |
| 暂存候选（`candidate:<doc>`） | `format: 1` | 忽略（除非在 `crit` 中） | 实例跳过且不上报，窗口无法通过 |
| 影子报告（`shadow:report:<window>:<instance>`） | `format: 1` | 忽略（除非在 `crit` 中） | 窗口查询返回 `503`，直到可读或被重写 |
| 窗口报告者（`shadow:reporters:<window>`） | `format: 1` | 忽略（除非在 `crit` 中） | 重写前无法评估窗口 |
| 实例状态及索引（`shadow:status:*`） | `format: 1`（含 `formatLevel` 与可选 `release`） | 忽略（除非在 `crit` 中） | `propagation` 不可读；不阻塞发布；可读前没有影子窗口可通过 |
| 会话（`token:family:<id>`） | `format: 1`（租户切换会话为 `format: 2`，含 `root`） | 忽略（除非在 `crit` 中，此时拒绝） | 刷新、登出或切换返回 `503` 并保留会话 |
| API key（`api-key:*`） | `format: 3` | 拒绝 | 拒绝该 key |
| 吊销、租约、限流计数器 | 标量 | 不适用 | 见上文键表 |

### Redis 要求 {#redis-requirements}

- **持久化与备份。** 请在持久化卷上至少开启 AOF（`appendfsync everysec` 或托管服务等价配置）——CoSec 不会检查
  `INFO persistence`。无持久化的 Redis 重启后会清空所有文档（重新发布前全部请求返回 `503`）、会话和吊销记录（已吊销令牌
  在访问令牌过期前会重新被接受）。定期备份 `<s>:*`，同时通过控制 API 的 `GET /documents/<doc>` 导出文档头部
  （[策略测试](../policies/testing.md#the-control-plane)），并至少演练一次恢复：用独立实例连接恢复后的 Redis 并执行
  [`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains)。恢复后需重新发布备份之后的变更，并重新吊销
  备份之后吊销过的令牌。
- **副本、故障转移与 `min-replicas-to-write`。** 部署带自动故障转移的副本（Sentinel、托管高可用或 Redis Cluster）。
  由于复制是异步的且控制面不等待副本确认，故障转移可能丢失刚确认的头部写入或吊销记录。建议配置 `min-replicas-to-write 1`
  （及 `min-replicas-max-lag`），让失去副本的主节点拒绝写入。在单主架构下，头部与索引同时丢失时只能通过数据面
  `cosec.snapshot.regressions`（`ERROR` 日志 `regressed from revision <a> to <b>`）察觉；在 Redis Cluster 中头部与索引
  位于不同槽位，丢失头部会导致索引领先——回收任务或历史修复会发现并记录 `ERROR`、累加 `cosec.control.revisions.lost` 并向
  变更监听器发送 `HEAD_LOST`（[故障排查](./troubleshooting.md#a-published-revision-is-no-longer-the-head)）。故障转移后
  请核对改动过的头部、运行 `verify-chain`，并重新吊销受影响令牌。
- **每个环境独立前缀。** [`cosec.key-prefix`](./configuration.md#key-prefix) 是同一 Redis 上多套部署间唯一的隔离手段；
  复用前缀会静默共享文档、吊销记录和控制面状态。
- **所有节点设置 `maxmemory-policy noeviction`。** 推荐为 CoSec 提供独占 Redis；若共用，则所有使用方必须共用
  `noeviction` 并统一规划容量。在 `allkeys-*` 下，被驱逐的应用或租户文档会被新加载方视为不存在，导致其 `DENY` 语句静默
  失效；在 `volatile-*` 下，吊销记录可能在到期前被驱逐，使已吊销令牌重新生效。
- **启动与运行期驱逐检查。** 启动时，CoSec 与 CoCache 都会通过 `INFO memory` 读取所有节点的 `maxmemory-policy`（遇到
  瞬时超时或断连最多重试 5 次，拒绝 `INFO` 则不重试）：
  - 若任一节点不是 `noeviction`、`INFO` 失败/被拒，或后端不可见，CoSec 默认拒绝启动。若托管 Redis 禁用 `INFO` 且你已确认
    设置为 `noeviction`，需同时配置 [`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot)
    （输出以 `!!!` 开头的 `WARN`）以及
    [`cocache.redis.assume-maxmemory-policy=noeviction`](./configuration.md#cocache-properties-that-affect-cosec)
    （CoCache 无论 `eviction-check` 为何都会拒绝 `allkeys-*` 和无法读取的 `INFO`；而在写入吊销条目之前拒绝 `volatile-*`
    的是 CoSec 的检查）。
  - 运行期间，CoSec 每隔 `revalidate-interval` 在独立线程复查，以及时发现 `CONFIG SET` 变更或配置异常的故障转移节点。
    只要存在可驱逐节点，`cosecSnapshotEviction` 健康指示器即变为 `DOWN`（附 `eviction` 详情）并在 `fail` 和 `warn` 两种
    模式下都记录 `ERROR`（[故障排查](./troubleshooting.md#cosecsnapshoteviction-is-down)）。策略不可读时，`fail` 下为
    `DOWN`，`warn` 下为 `UP`（`eviction: unknown`）。已安装文档的决策不受影响；请勿将该指示器放入就绪探针，仅用于告警。
- **仅从主节点读取。** CoCache 直接连接 `spring.data.redis.*` 指向的主节点且不设置 `ReadFrom`。注入给 API key、限流器和
  OAuth 状态的 `@Primary` `StringRedisTemplate` / `ReactiveStringRedisTemplate` 背后的 Lettuce 客户端也必须从主节点读取：
  配置任何非主节点的 `ReadFrom` 都会导致启动失败
  （[故障排查](./troubleshooting.md#startup-fails-because-redis-is-read-from-replicas)）。其他连接工厂（如 Jedis）请手动
  配置为主节点读取。
- **Redis 客户端与 ACL 命令。** CoCache 根据 `spring.data.redis.*` 自建 Lettuce 客户端；支持的 Redis 版本、拓扑及所需
  命令（含 `+info`）见 [CoCache ACL 文档](https://cocache.ahoo.me/operations/#acl)。通道需放行 `&<s>:*`（或各
  `&{keyPrefix}inv:*`）；使用 `cocache.redis.channel-mode: pubsub` 时还需放行 CoCache 探测键 `~cocache:!probe:*` 与
  `&cocache:!probe:*`，缺少通道权限会在启动时立即失败并提示所需模式。

### 单个文档的存储上限 {#how-much-one-document-stores}

控制面仅根据 `cosec.control.revisions.max-count`（默认 50）与固定的 8 MiB 文档上限推导单文档在 Redis 中的存储上界：

| 记录类型 | 最坏上限（默认） | 推导方式 |
|---|---|---|
| 修订记录 | 400 MB | `max-count` × 8 MiB（超出上限淘汰最旧修订；[修订、历史与回滚](#revisions-history-and-rollback)） |
| 未完成变更 | 400 MB | `max-count` × 8 MiB；超限后新提议返回 `409` `OPEN_LIMIT` |
| 已结束变更 | 900 MB | `max-count` × 最高 18 MB（10 MB 最大请求体 + 相当于一份文档的检查发现与审批升级项） |
| 修订索引 | 8 MB | 1 × 文档上限 |

单文档最坏上限约为 1.7 GB（乘以租户文档数，另加平台与应用文档）——这是租户管理员循环提议、放弃并发布最大体积变更所能达到
的上界，而非典型大小。调小 `max-count` 可按比例降低上述三类上限。请持续监控 `used_memory`：在 `noeviction` 下，Redis
写满会拒绝包括数据面在内的所有写入。启动日志行 `CoSec derived, not configured` 会输出当前主机的实际推导值。

### 键写入权限 {#who-may-write-which-keys}

只有控制面（和 `cosec-migrate`）写入文档与控制面记录。任何直接影响授权决策的键族都应通过 Redis ACL 严格限定给对应
进程：

| 键族 | 数据面实例所需权限 | 写入方 | 写权限风险 |
|---|---|---|---|
| `<s>:snapshot:*`、`<s>:candidate:*`、`<s>:candidate-staged:*` | 只读（`%R~`） | 控制面 | 直接改变所有决策；绝不授予数据面凭证 |
| `<s>:control:*` | 无 | 控制面 | 篡改文档与修订历史；绝不授予数据面凭证 |
| `<s>:shadow:*` | 自身报告、状态、常驻键及共享列表 | 各实例 | 误报影子窗口（只会阻塞窗口，绝不会让窗口通过） |
| `<s>:api-key:*` | 只读（`%R~`），除非该进程签发 key | API key 签发进程（`RedisApiKeyStore`） | **授权能力**：记录包含主体、租户、应用与角色，可伪造权限 |
| `<s>:token:*` | 启用 JWT 时读写 | 登录、刷新、登出、`TokenRevoker` | **授权能力**：删除吊销记录或改写令牌族可延长已吊销令牌/会话 |
| `<s>:rate-limiter:*` | 使用 Redis 限流器时读写 | 各实例（Lua） | 清零或耗尽计数桶（导致 `429` 或放宽限流，绝不授予访问） |
| `<s>:oauth:state:*`、`<s>:oauth:binding:*` | 仅社交登录进程读写 | 社交登录 | 伪造或丢弃进行中的登录（仍会校验浏览器绑定） |
| `&<s>:*`（通道） | 发布与订阅 | 各实例 | 触发实例重新读取 Redis（帧只含键名，不含值） |

通过 Redis ACL 落实上述隔离：

- **实例状态写入。** 每个带 `cosec-cocache` 的进程（包括未开启影子的网关、控制面宿主，以及启用 JWT 的 gateway 模式 IAM
  服务）都会写入自己的 `<s>:shadow:status:<instance>`、`<s>:shadow:resident:<instance>` 和 `<s>:shadow:instances:*`。
  缺少权限不会中断业务流量，但会记录一次 `ERROR`、累加 `cosec.instance.status.failed` 并在 `cosecInstanceStatus` 中显示
  `failingSince`，且该实例在 `GET /instances` 和 `propagation` 中不可见。
- **只读数据面凭证。** 不运行控制面的实例（类路径无 `cosec-control`，或在共用镜像中设置 `COSEC_CONTROL_ENABLED=false`）
  通过 `EVALSHA_RO`（Redis 7.0+）以只读方式打开快照与候选存储。试图通过
  `cocache.caches.PolicySnapshotCache.read-only` 或 `cocache.caches.CandidateCache.read-only` 改写该模式会导致启动失败。
  使用只读用户启动控制面进程也会在启动时失败（`Redis denied publishing to the invalidation channel[<s>:inv:snapshot]`）。
- **通道发布安全性。** 数据面用户需要在 `&<s>:*` 上发布影子失效消息（Redis ACL 无法对通道模式只授订阅不授发布）。即便
  数据面凭证泄露，伪造的快照失效帧也只会触发针对只读权威存储的合并重读（每文档至多 1 个在途、1 个排队），绝不会改变决策。
- **控制面凭证。** 授予 `<s>:` 下所有键权限，以及 [CoCache ACL 文档](https://cocache.ahoo.me/operations/#acl) 列出的
  集合脚本命令。
- **按实例隔离。** 若要限制每个 Pod 只能写自己的影子键，可为每个实例分配独立 Redis 用户，限定到
  `<s>:shadow:report:*:<instance>`、`<s>:shadow:status:<instance>` 与 `<s>:shadow:resident:<instance>`，并配置
  [`cosec.authorization.shadow.instance-id`](./configuration.md#shadow-windows)。共享列表
  （`<s>:shadow:reporters:*`、`<s>:shadow:instances:*`）经 Lua 脚本写入，无法用 ACL 设为只追加。控制面对任何可疑报告
  （实例或窗口不匹配、负计数、已上报实例缺失报告、或任一 `CANDIDATE_ERROR`）都会保持窗口打开（`503`）。

以默认前缀、`cosec.authorization.shadow.instance-id=pod-a`（键以每次启动刷新的 `pod-a.<后缀>` 结尾）与
`channel-mode: pubsub` 为例的 Redis 7 ACL（`sharded` 模式追加 `+spublish +ssubscribe +sunsubscribe`）：

```text
ACL SETUSER cosec-pod-a on >change-me resetkeys resetchannels -@all %R~cosec:snapshot:* %R~cosec:candidate:* %R~cosec:candidate-staged:* ~cosec:shadow:report: ~cosec:shadow:report:*:pod-a.* ~cosec:shadow:reporters:* ~cosec:shadow:status: ~cosec:shadow:status:pod-a.* ~cosec:shadow:resident: ~cosec:shadow:resident:pod-a.* ~cosec:shadow:instances:* ~cocache:!probe:*
ACL SETUSER cosec-pod-a +@connection +evalsha +eval +evalsha_ro +eval_ro +publish +subscribe +unsubscribe +info +get +getrange +strlen +set +del +pttl +type +hgetall +hkeys +hmget +hset +hdel +hlen +pexpire +persist +setrange +time &cosec:* &cocache:!probe:*
```

上述 ACL 禁止访问 `<s>:control:*`，并将写入收口到该 Pod 自己的影子键，由 CI 在真实 Redis 上逐字验证
（`DataPlaneAclTest`）：不带 `*` 的前缀 `~cosec:shadow:report:`、`~cosec:shadow:status:` 与 `~cosec:shadow:resident:`
为 CoCache 初始化缓存所必需，缺少会导致启动报 `NOPERM`。按上表按需补充功能键（`%R~<s>:api-key:*`、`~<s>:token:*`、
`~<s>:rate-limiter:*`、`~<s>:oauth:*`；成员关系无需任何键），上线前用 `ACL DRYRUN` 检验。

## 实例如何读取文档 {#how-instances-read-documents}

每个实例在内存中保存编译后的文档，决策时不访问 Redis。平台文档在启动时加载且永不驱逐；预热的应用和租户文档在就绪前
加载；其余应用和租户文档按需加载，超出由堆推导的上限后按 LRU 驱逐
（[由计算得出，而非配置](./configuration.md#computed-not-configured)）。

```mermaid
sequenceDiagram
    autonumber
    participant CP as 控制面
    participant R as Redis
    participant I as 实例
    CP->>R: 写入修订记录，再替换头部
    R-->>I: 失效消息
    I->>R: 条件读取头部
    R-->>I: 新的修订
    I->>I: 编译并装入
    loop 每个 revalidate-interval
        I->>R: 条件读取每个已装入的文档
        R-->>I: 未变化，或新的修订
    end
```

- **即时传播**（第 2–5 步）：收到 CoCache 失效消息后，实例绕过本地副本直接读取 Redis、编译新修订并原子替换。进行中的
  请求沿用开始时的修订，不会混用不同修订。
- **重新确认兜底**（第 6–7 步）：每隔 [`revalidate-interval`](./configuration.md#snapshot)（默认 10 秒，最长 5 分钟，
  不可关闭），实例对所有已装入文档和“不存在”条目执行一轮条件读取（并发度固定为 16；同一时间仅运行一轮，超时后下一轮立即
  衔接）。每轮只复用在本轮开始后发起的在途加载，否则等在途加载结束后再补读一次。若一轮在 30 秒内未确认任何文档且无在途
  读取（完全被慢编译阻塞），下一周期会放弃该轮并启动新轮；单份编译超过 30 秒的文档会被跳过并在编译完成后按需补读。
- **无文档 id 记录。** 不存在文档的 id 与已编译文档分开记录（2 GiB 堆上最多 256 个应用 id 和 65,280 个租户 id，占文档
  堆份额的 1/16）并随每轮重新确认，防止大量无效应用 id 凭证挤出已装入文档。
- **滞后告警。** 滞后指自 Redis 上次确认某文档经过的时间（正常低于 `revalidate-interval` + 一轮耗时，饱和时低于两轮）。
  超过 6 个间隔（默认 60 秒）以 `WARN` 记录 `Snapshot document [<doc>] revision <n> has not been confirmed for <lag>.`，
  超过 30 个间隔（5 分钟）以 `ERROR` 记录 `... is stale: not confirmed for <lag>.`（每文档每分钟至多一次）。
- **按滞后失败即拒绝的租户。** 对 [`fail-closed.tenants`](./configuration.md#snapshot) 中的租户（`*` 代表全部），一旦
  请求所读最旧文档滞后超过 `fail-closed.max-lag`（默认 30 分钟），请求返回 `503`（除非匹配到 `DENY`）。未列出的租户
  （默认为空）在 Redis 不可达期间继续基于已装入修订决策。
- **本地副本**仅用于冷加载（至多 [`local-max-age`](./configuration.md#snapshot)，默认 30 秒，立即按该年龄计滞后并向
  Redis 确认）。冷加载绝不信任本地的“文档不存在”。
- **宿主应用预热。** `cosec.authorization.scope.app-id` 与网关每条路由的 `cosec-app-id` 会随 `prewarm-apps` 在就绪前
  一并预热（[`prewarm-host-apps`](./configuration.md#snapshot)）。
- **冷加载与编译截止时间。** 冷加载最多等待[冷加载超时](./configuration.md#computed-not-configured)（2 秒，管道超时的
  40%）。编译继承所属加载的截止时间（冷加载 2 秒，重新加载为 30 秒存储读取超时）：超时的排队编译直接放弃；正在运行的编译
  无法中断，每份修订至多占一个编译线程，并以 `ERROR` 记录 `Compiling snapshot document [<doc>] revision <n> did not end within <budget>`
  （[故障排查](./troubleshooting.md#a-compilation-does-not-end)）。
- **平台变更触发的重编译。** 平台文档的限制或声明属性变化时，所有已持有应用与租户文档都会重新编译。遇到编译队列满的重编译
  会在冷加载超时内重试，期间沿用旧编译结果决策，超时后才失败即拒绝。
- **内存上限与突发驱逐。** 后台整理线程按 LRU 清理超出堆份额上限的条目。冷加载突发期间，单个族可短暂持有至多上限的 2 倍
  （最多超出上限 4,096 个，另加在途加载）；超出后，加载线程在返回请求前同步驱逐至多 64 个同类条目（默认上限下约 2–3.6 ms，
  每 50,000 条约 1 ms），其余交由后台线程清理。
- **Redis 故障转移后的修订回退。** 异步复制故障转移后若 Redis 返回更旧的修订，实例会装入 Redis 当前内容以与集群一致，
  并以 `ERROR` 记录 `Snapshot document [<doc>] regressed from revision <a> to <b>; ...`。请重新发布丢失的变更。

### 重新确认对 Redis 的开销 {#what-revalidation-costs-redis}

条件读取仅比对 CoCache 8 值头部的摘要，文档未变时不传输正文，每份文档消耗约 7–13 µs Redis CPU（1 KiB 到 4 MiB 几乎
无关；见[实测](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/perf/conditional-read/README.md)）。单节点负载约为
`实例数 × 每实例持有文档数 × 10 µs ÷ revalidate-interval`（100 个实例 × 10 份文档 / 10 秒 ≈ 单节点 0.1%）。

- 仅当文档数与副本数使重新确认负载显著时才调大 [`revalidate-interval`](./configuration.md#snapshot)（最长 5 分钟，6× 与
  30× 滞后阈值随之放大；见[为 SaaS 网关定容量](./deployment.md#sizing-a-saas-gateway)）。
- 始终保持平台文档精简：所有实例都会持有并在变更时整份读取平台文档；租户特有策略应放入租户文档。

## Redis 不可用时 {#when-redis-is-unavailable}

| 组件 | Redis 故障期间的行为 |
|---|---|
| 已装入文档 | 保留。继续基于已装入修订决策，滞后增长并按阈值记日志。 |
| 尚未装入的文档 | 冷加载失败或超时 → 返回 **`503`**（除非先匹配到 `DENY`）；下个请求重试。就绪所需文档（平台、预热文档）每 1–30 秒独立重试，故障期间启动的实例在 Redis 恢复后自动就绪。 |
| 无法解码或编译的文档 | 以失败状态装入 → 需要它的请求返回 **`503`**（除非先匹配 `DENY`），直到发布有效修订。 |
| 装入后从 Redis 消失的文档 | 失败即拒绝（`ERROR` 记录 `Snapshot document [<doc>] disappeared from the store; failing closed.`）→ 返回 **`503`**（除非先匹配 `DENY`），直到文档恢复。 |
| `fail-closed.tenants` 中滞后超限的租户 | 返回 **`503`**（除非先匹配 `DENY`）。 |
| 未发布平台文档 | 所有请求返回 **`503`**（[最初的文档](#the-first-documents)）。 |
| 令牌与主体吊销 | 请求校验默认**接受**签名有效且未过期的令牌（设为 `cosec.authentication.revocation.fail-closed=true` 则返回 **`503`**）。失败读取不缓存；挂起读取在认证超时的 30%（默认 300 毫秒）后超时。**令牌刷新始终失败即拒绝**，防止已吊销会话续签新令牌。 |
| `MembershipLoader` 成员关系 | 不受影响；本地缓存继续提供服务并回源加载器。丢失的失效消息在 `cosec.authorization.membership.ttl` 内过期。 |
| Redis API key（`cosec.api-key.store=redis`） | 返回 **`503`**。 |
| 限流计数器 | `strictFailure: true` 的规则返回 **`503`**；其他规则跳过（[限流](../policies/rate-limiting.md)）。 |
| 控制面 | 读取失败绝不降级为“不存在”，不会发布任何内容。因存储故障受阻的调用返回不带详情的 **`503`**（`WARN` 记录请求 id）；已存值无法解码返回 **`500`**（`ERROR` 记录键名）。维护任务记录日志并跳过本轮。 |
| 影子报告 | 写入失败记录日志并在下一上报周期重试；影子窗口保持打开。 |
| 暂存候选列表 | 回退为按键读取候选，每次故障记录一次 `WARN`（`The staged list cannot be read since it was at <instant>: ...`）。 |

**限制 Lettuce 重连缓冲队列。** 断连期间 Lettuce 默认使用无界队列缓冲命令，并在重连时加锁集中写出，可能阻塞事件循环。
建议通过 `LettuceClientConfigurationBuilderCustomizer` 为应用共享的 Lettuce 客户端配置 `requestQueueSize` 与
`REJECT_COMMANDS`（用于 API key、限流器与 OAuth 状态；CoCache 另行管理自有客户端，受 `cocache.redis.command-timeout`
约束）：

```kotlin
@Bean
fun boundedLettuce(): LettuceClientConfigurationBuilderCustomizer = LettuceClientConfigurationBuilderCustomizer {
    it.clientOptions(
        ClientOptions.builder()
            // 该客户端命令速率 × 命令超时（例如 1,000 cmd/s × 2 s = 2,000）。
            .requestQueueSize(2_000)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()
    )
}
```

超出 `requestQueueSize` 或断连期间命令立即失败，并按上表行为处理。

**在途加载与无文档应用槽位。** 在途冷加载按时间受限（30 秒存储读取超时，等待请求更早在 2 秒冷加载超时返回 `503`）而不按
数量受限，因此高速请求新应用 id 在 Redis 挂起期间最多会滞留 `速率 × 30 秒` 的在途加载（`cosec.snapshot.loads` 的
`result=timeout` 上升，但绝不会挤出已装入文档）。256 个无文档应用槽位（2 GiB 堆）由所有租户共享，大量不存在的应用 id 会
挤出真实无文档应用导致重读 Redis；若 `fail-closed.tenants` 的 `max-lag` 短于 `local-max-age`，命中本地副本的“不存在”
条目在 Redis 确认前会返回 `503`。租户 id 来自已验证凭证，无法被如此冲击。

请求校验时的吊销检查与非严格限流是失败即拒绝的两个明确例外（[安全模型](../guide/security-model.md)）；`503` 的响应与审计
排查见[故障排查](./troubleshooting.md#unavailable)。

## 发布文档 {#publishing-documents}

数据面实例从不写入文档。所有写入均通过控制面存储完成，保证每份文档都拥有完整的修订链：

- **控制面**（`cosec-control` + `cosec-cocache`）：运行时通过变更请求发布；
- **`cosec-migrate`**：用于初始播种、锁死恢复以及从 7.x 迁移。

每次发布先写修订记录，再基于基准修订摘要执行比较并设置（CAS）替换头部，确保读者不会看到半成品、并发发布者不会互相覆盖。
存储的文档是包含头部的完整 JSON 正文；实例直接从正文读取修订号（`SnapshotDocuments.read`）。

### 最初的文档 {#the-first-documents}

空 Redis 上所有请求（包括控制面自身请求）均返回 `503`，实例保持未就绪（[就绪](./deployment.md#readiness)）。缺失的平台
文档绝不会被当作空文档。使用 `cosec-migrate` 完成初始化：

1. **发布初始文档。**
   `cosec-migrate publish --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --in <dir>` 发布包含
   `platform.json`（必需）、`apps/<appId>.json`、`tenants/<tenantId>.json` 与 `report.json`（SHA-256 校验）的目录。
   它会编译全部文档、对照平台文档校验引用、拒绝 break-glass 绑定、优先发布平台文档，且绝不覆盖已有文档（`--resume` 跳过
   内容一致的已发布文档）。
2. **指定首位平台管理员。**
   `cosec-migrate bootstrap --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --platform-admin <principalId>`
   在 `tenant:(platform)` 中将该 `(platform)` 主体绑定到 `cosec:platform-admin`（修订类型 `BOOTSTRAP`）。若已存在管理员
   绑定则拒绝执行，除非传入 `--force` 用于管理员全部丢失时的恢复。平台文档仍须放行访问控制 API 的 HTTP 路由
   （[策略测试](../policies/testing.md)）。

退出码：`0` 成功，`1` 数据被拒或发布失败，`2` 用法错误。连接 Redis Cluster 时传 `--cluster` 与逗号分隔种子节点。7.x
数据转换见[升级](./upgrading.md)。

#### 初始化手写文档 {#seeding-documents-you-wrote-by-hand}

使用 `cosec-migrate publish --file <document.json> --document <platform|app:<id>|tenant:<id>>` 仅发布控制面无法自行创建的
平台文档，其余应用和租户文档均通过控制面发布：

1. **发布平台文档**：运行 `publish --file … --document platform`
   （[快速开始](../guide/quick-start.md#publish-the-platform-document)），放行管理员访问控制 API 的路径并配置平台策略。
2. **指定首位管理员**：运行 `cosec-migrate bootstrap`，并为该主体签发租户为 `(platform)`、应用为 `cosec-control` 的令牌
   （[之后修改文档](../guide/quick-start.md#change-a-document-later)）。
3. **通过 `:apply` 提交应用与租户文档**（`MERGE` 仅新增与更新并对省略的已有项给出 `WARNING`；`REPLACE` 在精确基准修订上
   移除省略项；见[变更](../policies/testing.md#changes)）：

   ```bash
   CONTROL=https://gateway.example.com/cosec/control/v1
   AUTH="Authorization: Bearer $PLATFORM_TOKEN"
   ID=$(jq -n --slurpfile document documents/apps/wms.json '{document: $document[0], mode: "MERGE", note: "seed wms"}' \
     | curl -s -X POST "$CONTROL/documents/app:wms:apply" -H "$AUTH" -H 'Content-Type: application/json' -d @- | jq -r .id)
   curl -s -X POST "$CONTROL/changes/$ID:skip-shadow" -H "$AUTH" -H 'Content-Type: application/json' -d '{"reason":"seeding"}'
   curl -s -X POST "$CONTROL/changes/$ID:publish" -H "$AUTH"
   ```

   仅在文档尚无生产流量时跳过影子窗口；若 `state` 为 `AWAITING_APPROVAL`，需由第二位管理员批准
   （[审批](../policies/testing.md#approval)）。

### 通过控制面发布 {#publishing-through-the-control-plane}

运行时所有变更均经 [`cosec.control.http.base-path`](./configuration.md#control-plane) 流转：基于基准修订提议、检查、
按需经历影子窗口与审批，然后发布（基准已变时返回 `CONFLICTED` 需变基；见[策略测试](../policies/testing.md)）。发布后，
同宿主实例立即收到通知，其他实例经 CoCache 失效消息同步。

**授出分析依赖的应用列表完整性。** 租户变更的授出分析读取 `<s>:control:apps:all` 及其中每个应用头部，且仅信任 `complete`
为 true 的列表：

- 每次发布应用文档都会在写头部前先登记到 `<s>:control:apps:all`（列表不存在时以不完整状态新建）。
- 发布平台文档第 1 版修订时，仅当 `apps:all` 已涵盖 `<s>:control:documents:all` 中的全部应用才将其标记为完整。
- [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) 根据 `documents:all` 重建
  `apps:all` 并标记为完整。
- 每个控制面实例在启动时（及首次分析前）和每轮回收任务开始前都会核对 `apps:all` 与 `documents:all`：若发现任何带头部
  （或头部不可读）的应用遗漏，即将其标回不完整并记录 `WARN`。

当 `apps:all` 缺失、不完整、不可读、含非法条目或遗漏变更点名的应用时，授出者在未知应用中的权限视为未知：跨应用授出
（`app: "*"`、附加策略）及不可读应用中的授出均进入审批（`UNREADABLE`），并每分钟至多记录一次提示运行 `repair-references`
的 `WARN`。由于对账依赖 Redis 持久保留已确认的 `apps:all` 与 `documents:all` 写入，切勿绕过控制面或 `cosec-migrate` 直接
写文档，并确保 Redis 持久化到位（[Redis 要求](#redis-requirements)）。

**索引空间估算。** `<s>:control:documents:all` 每份文档约占 14 字节（10 万租户约 1.4 MB，不含 Redis 哈希开销）。反向引用
集合每个引用修订约占 15 字节（全租户引用策略在 1 万/5 万租户下约 150 KB/750 KB；1 万租户各引用 21 个策略约 3 MB）。

### 发布时比较的内容 {#what-a-publish-compares}

一次发布仅对目标文档头部执行 CAS；检查阶段读取的其他头部（平台、应用、租户文档）位于不同键及 Redis Cluster 槽位，可能在
写入前的极短窗口内变化。收紧授出者权限不会收回此前已完成的授出，因此多数并发写入可安全串行化；只有两个变更各自移除对方
授出依赖的权限且落在同一窗口时例外。

写入完成后，控制面仅比对已记录头部与应用列表的摘要（不解码文档），即便客户端断开也会在限时内跑完：

- 若任一头部或应用列表变动或不可读，则在当前头部重新运行授出分析并记录事件：无新增审批升级项记为 `HEADS_MOVED`，有新增
  或分析失败记为 `REVIEW_NEEDED`（列出变动头部与分析结论；[控制面变更日志](./observability.md#control-plane-change-log)）。
- 摘要比对超时记为 `REVIEW_NEEDED`（升级原因 `DETECTION_TIMED_OUT`）。
- 不会自动回滚；请复核 `REVIEW_NEEDED` 的升级项，若不应保留则提议移除变更或执行回滚。

### 修订、历史与回滚 {#revisions-history-and-rollback}

每次发布生成编号为 `基准 + 1` 的新修订，记录发布者、审批者、影子窗口和来源变更。控制 API 如下（`<doc>` 为 `platform`、
`app:<appId>` 或 `tenant:<tenantId>`）：

| 请求 | 响应 |
|---|---|
| `GET /documents/<doc>` | 当前头部 |
| `GET /documents/<doc>/revisions?before=&limit=` | 修订历史，最新在前（默认 20 条，最多 200 条） |
| `GET /documents/<doc>/revisions/<n>` | 修订 `<n>`（已回收返回 `410`） |
| `GET /documents/<doc>/diff?from=&to=` | 两个修订之间的差异 |
| `GET /documents/<doc>/revisions/<n>/propagation` | 最近 1 分钟上报过状态的实例数（`recent`）、持有 `<doc>` 的实例数（`holding`）、已装入 `>= <n>` 的实例数（`installed`）及常驻记录不可读数（`unknown`），至多缓存 5 秒（`asOf`）。`installed == holding` 且 `unknown == 0` 表示无实例落后；`holding: 0` 表示下个请求将直接加载已发布修订（[传播](../policies/testing.md#propagation)） |
| `POST /documents/<doc>:rollback`（`{"revision": <n>, "note": "..."}`，恢复 `nomatch` DENY 时附带 `confirmations`） | 创建变更（`201`），将文档恢复为修订 `<n>` 的内容 |

回滚与其他变更一样须经检查、影子窗口与审批，并生成新修订，历史只增不减。会重新引入 break-glass 绑定的回滚一律被拒绝。

**链完整性与头部权威。** 每条修订记录父修订编号与摘要；故障转移后可运行只读命令
[`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains) 检查断链。头部是历史的唯一权威：若修订索引
落后于头部或在部分恢复后发生分叉，历史读取会从头部沿链回溯修复索引，将旧分支留待回收，并记一条 `WARN` 列出丢弃与保留的
摘要。若链中缺失某条记录，其下的修订返回 `410` 并记警告而不删除索引项——从备份恢复该记录后历史即重新可见。

**维护任务。** 每个控制面实例运行两项后台任务（各自在首个间隔后启动）：

- **修订回收**（每 1 小时，[由计算得出](./configuration.md#computed-not-configured)）。删除超出最近 `max-count`（50）
  个且早于 `min-age`（7 天）的修订记录，以及超过 1 小时仍未成为头部的孤立发布记录。绝不删除头部、未完成变更所依赖的修订，
  且任一未完成变更不可读时跳过本轮。另设有不区分 `min-age` 的硬上限（头部与未完成变更基准除外）：单文档修订总大小不超过
  `max-count × 8 MiB`（默认 400 MB），超出最近 `max-count` 的索引项不超过 26,214 条（8 MiB ÷ 320 字节）。在 `min-age`
  内被提前清理的记录会计入 `cosec.control.revisions.reclaimed-young` 并记 `WARN`（每轮至多一次）。无可回收项的文档仅读
  索引和头部后跳过；其余在按文档租约（`reclaim:<doc>`）下执行，先移出索引再删记录，删除失败则由下轮重试。
- **关闭影子窗口**（每 `cosec.control.shadow.min-duration` 的 1/15，默认 1 分钟），持有 `shadow-windows` 租约。

两项任务都会使超过 [`cosec.control.changes.expire-after`](./configuration.md#control-plane)（默认 7 天）的未完成变更过期。
任务失败仅记日志并于下一周期重试；已回收的修订返回 `410`。

### 从锁死状态恢复 {#recovering-from-a-lock-out}

控制面请求本身也受文档授权约束，因此误改 `platform`、`tenant:(platform)` 或控制应用文档可能导致无人能访问控制面。控制面
要求发布者显式确认此类变更（[发布与回滚](../policies/testing.md#publishing-and-rolling-back)）；若仍发生锁死，由持有
Redis 存储凭证的运维人员运行 `cosec-migrate restore` 恢复（仅用于锁死应急，切勿用于日常发布）：

```bash
cosec-migrate restore --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --document platform --revision 11
```

不带 `--confirm` 时仅打印演练计划（当前头部修订、来源、目标新修订）而不写入。随后传入 `--confirm <头部修订>`（或以
`--file <document.json>` 代替 `--revision`）执行恢复：它会编译文档、写入修订记录并对头部做 CAS 替换；若头部已变动或来源
含 break-glass 绑定则直接拒绝。锁死修订不会删除，仍留在历史中。

恢复产生的新修订来源（provenance）署名为 `cosec-migrate`，类型为 `ROLLBACK`（来自修订）或 `MIGRATE`（来自文件），变更
说明为 `restored from revision <n> by cosec-migrate restore`（或 `restored from a file by cosec-migrate restore`）。
由于 `cosec-migrate` 运行在控制面宿主之外，控制面变更监听器（含 Kafka 变更审计）不会收到事件，修订记录本身即审计证据。
各数据面实例像安装普通新头部一样加载它。

**下一步：** 查看 CoSec 做出的决策与指标，见[可观测性](./observability.md)。
