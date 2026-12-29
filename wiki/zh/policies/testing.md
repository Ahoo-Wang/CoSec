---
title: "测试策略"
description: "通过控制面安全地修改策略：校验与编译错误、simulate 与 explain、影子窗口、审批、发布、回滚和访问审查。"
---

# 测试策略 {#testing-policies}

面向在生产环境发布策略变更的策略作者和评审人员。所有线上文档变更都经过控制面：校验与编译候选文档、可选在影子窗口用线上流量试运行、无法证明安全时要求第二人审批，最后原子发布。本指南涵盖这套控制面流程以及 `cosec-testkit` 离线测试。文档字段语法见[策略语言](./language.md)。

## 用测试证明 {#prove-it-with-a-test}

在文档进入控制面之前，可在本地构建中用生产同款引擎证明其决策行为。`cosec-testkit` 提供三个层次：

| 目标 | 工具 | 章节 |
|---|---|---|
| 用紧邻文档的场景文件断言 Permit/Deny 结果 | `PolicyTestKit` | [测试决策](#testing-decisions) |
| 在真实管道下测试状态码、problem、监听器或读取 `SecurityContext` 的处理器 | `PipelineFixture` | [用真实管道测试代码](#testing-your-code-against-a-real-pipeline) |
| 单元测试读取 `SecurityContext` 的处理器或函数 | `PermittedRequest` | [测试你的应用](#testing-your-application) |

也可以直接用 `cosec-document` 校验和编译文档（[CI 中的策略](#policies-in-ci)）。下文介绍如何通过控制面安全修改线上文档。

## 控制面 {#the-control-plane}

`cosec-control` 模块（依赖 `cosec-cocache`，文档保存在 Redis 中）在 `{cosec.control.http.base-path}/v1`（默认 `/cosec/control/v1`）提供 HTTP API。配置项在 `cosec.control.*`（[配置](../operations/configuration.md)）；存储结构与初始发布见[存储](../operations/storage.md)。

控制请求先经过宿主数据面管道（完成认证并允许访问该 API 路径），再以同一主体在应用 `cosec.control.app-id`（默认 `cosec-control`）内按 `cosec:<verb>` 对目标文档（`doc/platform`、`doc/app/<appId>`、`doc/tenant/<tenantId>`）或条目二次授权。条目 id 是资源路径中的单个片段，因此变更不能写入含 `/` 的 id（唯一例外是权限策略 `perm:<app>/<id>` 中紧跟应用后的 `/`，规则用 `perm:<app>/*` 匹配；`<id>` 与目录权限 id 均不得含 `/`）。在任何策略之前，租户隔离硬规则优先执行：租户主体只能操作本租户文档，`platform` 与 `app:*` 文档仅归 `(platform)` 主体所有。

| 步骤 | 所需动作 |
|---|---|
| 读取文档、历史、差异 | `cosec:read` |
| 提议、`:apply`、`:rebase` | 对每个写入或删除的条目需要 `cosec:write`；对每个写入绑定的作用域以及派生新绑定的角色作用域需要 `cosec:grant`（`:apply` 与 `:rollback` 另需 `cosec:read`） |
| 开启影子窗口、发布 | `cosec:publish`（break-glass 申请与吊销改为 `cosec:breakglass`） |
| 跳过影子窗口 | `cosec:skip-shadow` |
| 审批、驳回 | `cosec:approve` |
| `simulate`、`explain`、`analyze` | 在决策租户文档上需要 `cosec:simulate` / `cosec:explain`（匿名请求为 `(0)`）；在查询租户文档上需要 `cosec:analyze` |

`cosec:grant` 按 `scope/<tenant>/<app>/<space>` 检查（`*` 表示任意应用/空间；默认空间写作 `(default)`，如 `scope/acme/order/(default)` —— 以 `(` 开头的空间 id 归 CoSec 保留）。

内置运维策略：
- `cosec:platform-admin` —— 对所有文档拥有全部控制动作。
- `cosec:tenant-admin` —— 对本租户文档拥有 `read`、`write`、`grant`、`publish`、`simulate`、`explain`、`analyze`、`shadow-read`、`skip-shadow`。
- `cosec:tenant-viewer` —— 同 `cosec:tenant-admin`，不含 `write`、`grant`、`publish`、`skip-shadow`。

| 方法和路径 | 用途 |
|---|---|
| `GET /documents?kind=tenant\|app&after=&limit=` | 分页列出租户或应用文档（[列出文档](#listing-documents)）。 |
| `GET /documents/{key}` | 当前修订（`platform`、`app:<appId>` 或 `tenant:<tenantId>`）。 |
| `GET /documents/{key}/revisions?before=&limit=` | 修订历史，最新在前（`limit` 1–200，默认 20）。 |
| `GET /documents/{key}/revisions/{revision}` | 保留的修订（已回收时返回 `410`）。 |
| `GET /documents/{key}/diff?from=&to=` | [展开后](./role-permissions.md#roles)文档间增删改的策略与绑定、原始 `roles`，以及 `sections`（`catalog`、`boundary`、`limits`、`attributes`、`rateLimits` 中有差异的部分，按该顺序；无差异为 `[]`）。 |
| `GET /documents/{key}/revisions/{revision}/propagation` | 修订在各实例的传播进度（[传播](#propagation)）。 |
| `POST /documents/{key}:apply`、`POST /documents/{key}:rollback` | 提交整份文档变更或回滚到旧修订。 |
| `POST /changes`、`GET /changes/{id}` | 提议或读取变更。 |
| `POST /changes:check`、`POST /documents/{key}:check` | 仅做校验与授出分析，不落盘（[只检查不提议](#checking-without-proposing)）。 |
| `GET /changes?document=&state=&after=&limit=` | 按文档、状态或两者查找未完成变更（[查找未完成的变更](#finding-open-changes)）。 |
| `POST /changes/{id}:rebase`、`:shadow`、`:skip-shadow`、`:approve`、`:reject`、`:abandon`、`:publish` | 推进变更生命周期。 |
| `POST /break-glass`、`POST /break-glass/{change}:approve`、`DELETE /break-glass/{bindingId}?reason=` | 申请、审批或吊销 break-glass（[安全模型](../guide/security-model.md#break-glass)）。吊销仅在绑定停止授权后返回 `200`，不存在返回 `404`，其余情况（含普通绑定）返回 `409`（[抢占被占用的暂存槽](#taking-a-busy-slot)）。 |
| `POST /simulate`、`POST /explain`、`POST /analyze` | 只读决策模拟、历史回溯或访问审查。 |
| `GET /instances` | 最近一小时上报过状态的 CoSec 实例（[存储的读方](#instances)）。 |

路径参数（`{key}`、`{id}`、`{revision}`、`{bindingId}`）在按 `/` 分段后做一次百分号解码：`tenant:acme%20west` 解码为 `acme west`，`tenant%3Aacme` 为 `tenant:acme`，`%2F` 留在段内，`+` 保持 `+`，`%2520` 解码为 `%20`。畸形转义（`%zz`、孤立 `%`、非 UTF-8 字节）返回 `400`。固定路径段（`documents`、`revisions`、`:apply`）按字面精确匹配，且仅服务确切路径（末尾 `/` 为 `404`；空段在管道中即返回 `400`）。

**错误与上限**：
- 所有错误均返回 `application/problem+json`。`400`、`409`、`410`、`412`、`422`、`428` 在 `detail` 中说明原因（从不泄露原始异常消息）；`401`、`403`、`404`、`500`、`503` 不带 `detail`，避免暴露资源是否存在。无主体的请求（即使管道匿名放行）在读取请求体前即返回 `401`。路径、查询或请求体中含落单 UTF-16 代理项在路由前返回 `400`。已存文档解码失败返回 `500`；变更记录解码失败返回无详情的 `503`。详细原因由控制面主机以 `INFO` 连同 `requestId` 记入日志（[故障排查](../operations/troubleshooting.md#control-plane-errors)）。
- `409` 响应携带机器可读的 `conflict` 字段（`contract/control/conflict.json` —— 请读取 `conflict` 而非 `detail`）：`BASE_MOVED`、`SLOT_HELD`（`heldBy` 给出占槽变更）、`STATE`、`CANDIDATE_MOVED`、`WINDOW_OPEN`、`WINDOW_BLOCKED`、`CONTENDED`、`EXISTS` 或 `OPEN_LIMIT`（`heldBy` 给出最老变更）。
- **未完成变更上限**：单文档最多保留 `cosec.control.revisions.max-count`（默认 50）条未完成变更，且总大小不超过 `max-count` × 8 MB（默认 400 MB）；单条变更记录超过 18 MB 时返回 `422`。达到上限时，自动放弃调用方自己最老的失败 `DRAFT` 以腾出名额（不自动放弃其他变更；break-glass 不受此限）。每份文档保留最近 `max-count` 条已结束变更；每小时回收任务清理早于 `min-age` 且其发布修订已不再保留的已结束变更（之后 `GET /changes/{id}` 返回 `404`，保留修订中的 `provenance` 仍完整记录）。

## 校验策略 {#validating-policies}

每项提议在进入 `CHECKED` 前都会针对当前文档头校验，结果写入 `findings`（含 `check`、JSON `path`、`message`、HTTP `status`、`severity`）：

| 检查 | 状态码 | 发现内容 |
|---|---|---|
| `V1` | 400 | 候选无法解码为文档。 |
| `V2` | 400、422、503 | 文档超过 8 MB；计数抬升超过平台[条目预算](./language.md#entry-budgets)（`$.policies` 或 `$.bindings` 处 `422`；未抬升的存量超预算计数为 `WARNING`）；id 使用保留前缀（`cosec:`、`g:`、`r:`、`role:`）；写入条目 id 含 `/`（`422`，`perm:<app>/<id>` 应用后的 `/` 除外）；租户策略与平台策略 id 冲突且非完全副本（忽略 `nomatch` DENY 确认；完全副本是[分区方案](../operations/upgrading.md#partition-plan)的第一步）；平台策略与租户已定义/绑定策略 id 冲突，或在租户持有副本期间修改（租户文档不可读时 `503`）；绑定使用非法应用 id（`$.bindings[i].app` 处 `400`）。 |
| `COMPILE` | 422 | 策略、条件、模式、绑定或限流规则在平台限制/属性及控制面主机 `AttributeProvider` 下编译失败。 |
| `REFERENCES` | 422 | 悬空策略引用或绑定了边界；平台/应用变更删除被其他文档引用的策略（含简写派生权限）或切换被引用策略的边界标志；平台/应用基准头超出角色派生上限导致无法比较删除项；租户 `boundary` 未指向平台边界。 |
| `OPERATION` | 422 | 删除不存在条目，或写入文档种类不支持的字段。 |
| `IF_MATCH` | 412 | 条目摘要与 `ifMatch` 不一致。 |
| `V3`（警告） | | 平台 `limits` 或 `attributes` 变更：所有实例将重编译应用/租户文档，编译失败的文档将失败即拒绝。 |
| `REFERENCES`（警告） | | 角色遮蔽或无效权限：租户角色与所属应用系统角色重名；应用系统角色与其他应用重名（其他应用头不记入 `checkedWith`，读不到的应用另发警告）；带空间的租户角色引用仅默认空间生效的简写权限（[角色](./role-permissions.md#roles)）。 |
| `ROUTES`（警告） | | `http:` DENY 或限流规则会被已映射服务路由绕过（[路由映射](../scenarios/route-maps.md)），报告总数与前五条。需配置 [`cosec.control.analysis.route-maps`](../operations/configuration.md#control-plane)（未配置时提示缺少路由映射）。 |

存在任意 `ERROR` 的变更停留在 `DRAFT`（不可暂存或发布，需重新提议修复）。无错误的变更成为 `CHECKED`。发布前一切不生效，`:publish` 时会按当前文档头重新编译。

### 只检查不提议 {#checking-without-proposing}

`POST /changes:check`（同 `POST /changes` 请求体）和 `POST /documents/{key}:check`（同 `:apply` 请求体）执行完整校验与授出分析但不持久化（`contract/control/change-check.json`）：返回 `state`（`CHECKED` 或 `DRAFT`）、`findings`、`escalations` 和 `base`（无 `candidate`，因确认 `nomatch` DENY 需写入变更 id）。不占暂存槽、不分配变更 id、不写变更事件。

检查与提议执行完全一致的鉴权与 `409 BASE_MOVED` 规则（服务端口及 `ControlService.check`/`checkApply`、`ControlClient.check`/`checkApply` 均提供租户文档检查）。检查不锁定文档头，正式提议前头修订仍可能推进。

## 模拟请求 {#simulating-a-request}

`POST /simulate` 按数据面逻辑在当前文档（及可选变更候选）上求值模拟请求：

```json
{
  "request": {
    "tenant": "acme",
    "principal": "bob",
    "roles": ["clerk@team-a"],
    "app": "order",
    "space": "team-a",
    "action": "order:ship",
    "resource": "order/42",
    "time": "2026-11-01T09:30:00Z"
  },
  "candidate": "<change id>"
}
```

| 字段 | 含义 |
|---|---|
| `tenant` | 必填：决策所在租户（匿名请求为 `(0)`）。 |
| `principal` | 主体 id；匿名请求省略（在 `(0)` 上决策；匿名请求指定其他 `tenant` 在检查 `(0)` 的 `cosec:simulate` 后返回 `400`）。 |
| `roles`、`policies` | 成员关系（`role` 或 `role@space`）与附加策略 id。 |
| `app`、`space` | 声明的作用域；空间成员关系按数据面规则检查。 |
| `action` | 必填，`service:verb`（未映射 HTTP 为 `http:GET`）。`http:HEAD` 按 `http:GET` 执行；小写 `http` 动词返回 `400`。 |
| `resource` | 必填：`type/id` 或以 `/` 开头的 HTTP 路径，按管道规则规范化（非法路径或超长类型化 id 返回 `400`；剥离 `;` 路径参数）。 |
| `remoteIp`、`time` | 客户端 IP 与 ISO 时刻（默认当前时间）。 |
| `principalBindings`、`breakGlass` | 控制凭证能力的布尔值（默认均为 `true`，对应 CoSec 令牌）。模拟 API key 时设 `breakGlass: false`；带角色上限的 API key 同时设 `principalBindings: false`（附加策略与主体 ALLOW 不再授权，其 DENY 仍生效）。对非令牌凭证务必显式设置两项，避免误报 Permit。 |

响应包含 `enforced`、可选 `candidate` 与 `differs`。每侧决策给出 `Permit`、`Deny`、`Indeterminate`（附 `cause`）或 `Rejected`（附 `reason`：`APP_MISMATCH` 或 `SPACE_NOT_MEMBER`），以及 `by` 和求值追踪。定义在调用方无权读取文档中的语句会被隐藏并计入 `redacted`。`differs` 比较两侧结果（含失败类型与消息）。

- **文档加载**：读取 `platform`、租户文档，以及请求在应用内有角色或租户文档将应用权限策略绑定给 `Anyone`/主体时的 `app:<app>`（租户候选以候选为准）。无法编译的租户文档视为未解析；为请求未读取的文档传入 `candidate` 返回 `400`。
- **请求头与外部属性**：被所读文档引用的请求头若出现不同值的重复项，返回 `400` 且不点名请求头（相同值合并）。模拟不含令牌属性且不拉取 `ext.*`（按 `onMissing` 处理）。
- **编译缓存**：控制面主机按摘要缓存已解码/编译的头修订与保留修订（供 `simulate`、`explain`、`analyze` 和锁死检查共用），上限为快照堆份额的 1/3（2 GiB 堆约 170 MB；单文档解码计 `4×` 存储大小，每种平台编译形态再计 `8×`，最多两种）。超过缓存一半（2 GiB 下存储约 7 MB）的文档不缓存，每次调用现编译。请用按租户限流保护计算密集路由（[限流](./rate-limiting.md#the-control-api)）。

## 用 explain 调试决策 {#debugging-a-decision-with-explain}

`POST /explain` 接受相同的 `request`（鉴权与校验同 `simulate`）及可选的审计事件修订 `at`（`{"platform": 12, "app": 3, "tenant": 4}`）。它在这些保留修订上求值（任一已回收则返回 `410` 且不点名文档或修订），返回决策、追踪和 `version`（未读应用文档时省略 `app`；`version` 可直接回填为 `at`）。字段细节与定位方式见[代码中的检查](../integration/checks.md)。

## 变更 {#changes}

变更是在单份文档 `base` 修订上应用的一组条目操作：

```json
{
  "document": "tenant:acme",
  "base": 4,
  "note": "Let auditors read orders",
  "operations": [
    {
      "op": "putBinding",
      "binding": {
        "id": "auditor-reads-orders",
        "subject": { "role": "auditor" },
        "app": "order",
        "space": "",
        "policy": "perm:order/read"
      }
    }
  ]
}
```

| 操作 | 字段 | 效果 |
|---|---|---|
| `putPolicy` | `policy`，可选 `ifMatch` | 按 id 新增或替换策略。 |
| `removePolicy` | `id`，可选 `ifMatch` | 删除策略。 |
| `putBinding` | `binding`，可选 `ifMatch` | 按 id 新增或替换绑定。 |
| `removeBinding` | `id`，可选 `ifMatch` | 删除绑定。 |
| `putRole` | `role`，可选 `ifMatch` | 整体新增或替换角色（应用与租户文档）。 |
| `removeRole` | `id`，可选 `ifMatch` | 删除角色。 |
| `putRateLimit` | `rateLimit`，可选 `ifMatch` | 新增或原地替换限流规则。 |
| `removeRateLimit` | `id`，可选 `ifMatch` | 删除限流规则。 |
| `putCatalog` | `catalog` | 设置应用目录；省略 `catalog` 则删除目录。 |
| `setLimits` | `limits`（全部 6 项正整数条件限制及可选[条目预算](./language.md#entry-budgets)） | 整体替换平台 `limits`（省略的预算恢复默认；省略 `limits` 全部恢复默认）。非整数返回 `400`。 |
| `setAttributes` | `attributes`（数组） | 设置平台外部属性；省略则清空。非数组返回 `400`。 |

**请求体大小与工作预算保护**：
- 单次变更最多包含 `maxChangeOperations`（默认 20,000）个操作，携带文档的路由请求体上限 10 MB（超出在检查操作前即返回 `400`）。不带文档的路由（`simulate`、`explain`、`analyze`、生命周期步骤、`:rollback`、break-glass）请求体上限 64 KB（解析前返回 `400`）。
- 解析文档请求体（或解码未缓存大文档）前，控制面会按调用方租户计入工作预算（路径含文档时先过租户隔离）。预算紧张时最多等待管道超时的一半，超时返回 `503` 及 `Retry-After: 1`。有其他租户等待时单租户最多占用一半预算；单次大请求最高计为整份预算，保证最重调用也能独自完成。

**乐观并发与整份应用**：
- `ifMatch` 为已存储条目的 SHA-256，不匹配返回 `412`；过期 `base` 返回 `409 BASE_MOVED`。
- `POST /documents/{key}:apply`（`{"document", "mode", "note"}`）按整份文档生成操作：
  - `MERGE` 只增改不删除；每个保留了省略条目的节会报 `OPERATION` `WARNING` 并列出保留 id。
  - `REPLACE` 同时删除省略条目，并核对文件头 `revision` 与当前头是否一致（未发布文档除外；头已移动返回 `409`）。
- 使用 `:apply` 设置租户 `boundary` 或平台 `boundaries.default`。租户主体无权删除或修改平台设定的边界（`403`）。
- `onMissing: "nomatch"` DENY 必须在 `confirmations` 中附带对应确认（`{"policy", "statement", "digest", "kind": "deny-nomatch"}`）方可发布。

```mermaid
flowchart LR
    D[DRAFT] -->|检查通过| C[CHECKED]
    C -->|shadow| S[SHADOWING]
    S -->|窗口关闭| R[READY]
    C -->|skip-shadow| R
    S -->|窗口关闭，<br>需要审批| A[AWAITING_APPROVAL]
    C -->|skip-shadow，<br>需要审批| A
    A -->|approve| R
    R -->|publish| P[PUBLISHED]
    S -->|base 已变化| X[CONFLICTED]
    A -->|base 已变化| X
    R -->|base 已变化| X
    X -->|rebase| D
```

**生命周期与过期**：
- 每份文档同一时间最多允许一个暂存变更（`SHADOWING`、`AWAITING_APPROVAL` 或 `READY`）；再暂存返回 `409 SLOT_HELD`。写候选失败或被取消时会归还槽位并退回 `CHECKED`；`SHADOWING` 启动一分钟后若候选缺失，维护任务释放槽位、记 `FAILED` 事件并退回 `CHECKED`。
- 未完成变更在提议 `cosec.control.changes.expire-after`（默认 7 天）后过期（下次读取标为 `EXPIRED`；维护任务每小时扫描未完成变更，每 1/15 `shadow.min-duration` 即默认 1 分钟扫描 `SHADOWING` 变更）。
- 作者可将 `CONFLICTED`、`DRAFT` 或 `CHECKED` 变更 `:rebase` 到当前头（重跑全部检查并清除旧审批与影子证据）。
- 作者或 `cosec:publish` 持有者可 `:abandon` 变更（边界变更仅平台主体可放弃；生效中的 break-glass 吊销仅作者可放弃）。每次放弃都记 `ABANDONED` 事件并写明作者；放弃 break-glass 变更必须经过 `REQUIRED` 变更监听器（缺少时返回 `503`）。

### 变更的应答 {#what-a-change-answers}

所有返回变更的路由（`POST /changes`、`GET /changes/{id}`、各推进步骤、`:apply`、`:rollback` 以及 break-glass 申请/审批）遵循同一契约（`contract/control/change.json`）：

- **始终返回**：`id`、`key`、`base`（`revision`，可选 `digest`）、`operations`、`author`（`tenant`、`principal`）、`note`、`kind`、`state`、`findings`、`createdAt`、`updatedAt`。
- **按需返回**：`candidate`（供审批核对的摘要）、`skipShadow`（原因）、`publishedRevision`、`escalations`、`approval`（`approver`、`at`、`candidate`、`covers`，可选 `kind`：`PERSON` 或 `WORKLOAD`）、`shadow`（`window`、`startedAt`，关闭后含 `closed`，内有 `closedAt`/`blocked`/`insufficient`/`counts`/可选 `vanished`；未关闭时 `GET /changes/{id}` 另附 `acknowledged` 与 `waitingFor`，后者含最多 20 个已排序 `instances` 与 `more`）、`confirmations`、`origin`。
- **永不暴露**：内部存储状态（`checkedWith` 头集合、已上报实例集、审批人权限快照）。

`escalations` 设有上界（`contract/control/escalations.json`）：授出分析按“策略语句 + 原因”分组（最多 200 组，每组至多 3 条截断至 256 字符的示例，超出归入一条 `TOO_LARGE`）；非授出分析项按受影响的条目、文档或边界逐一列出。

`origin` 记录请求创建变更时的作者身份来源（`GET /changes` 列表不含此字段）：
- **所有读方**可见 `asserted`（`true` 表示信任 `CoSec-Identity` 而非本机验签凭证）与 `via.method`（`jwt`、`api-key`、`service` 或 `in-process`）。
- **对变更文档有 `cosec:approve` 或对 `platform` 有 `cosec:read` 的读方**额外可见 `via.credential`（仅 id，不含密钥）、`via.request` 与 `peer`（连接地址）。
- **其他读方**（含作者本人及授权结果非 Permit 的读方）完全不可见上述三项。

完整字段定义及封闭枚举集合（`state`、`kind`、`severity`、`escalationReason`、`shadowOutcome`、`decision`、`cause`、`reason`、`effect`、`outcome`、`conflict`、`approverKind`）见 [`contract/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract/control)，并由契约测试守护。

### 列出文档 {#listing-documents}

`GET /documents?kind=tenant`（或 `kind=app`）按 key 排序返回 `{"documents": [{"key": "tenant:acme"}, ...], "next": "...", "asOf": "..."}`（`limit` 1–200，默认 20；`after` 传上一页的 `next`）。接口读取控制存储索引（不读文档内容，因此首次发布未完成的文档也可能出现而读取时报 `404`），每台控制面主机至多每 5 秒刷新一次（`asOf` 标明读取时刻）。仅可见自身文档的租户主体直接检查本租户索引，不拉取全量列表。

鉴权规则：
- **全量列表**：对该层拥有 `cosec:read`（`doc/tenant` 或 `doc/app`）。层读取只揭示存在性，不授予内容读取（`cosec:platform-admin` 与 `doc/tenant/**` 已含该权限；仅授予列表权限可在 `cosec-control` 绑定 `doc/tenant` 的 `cosec:read`）。
- **仅自身文档**：请求 `kind=tenant` 且对本租户文档有 `cosec:read` 的租户主体。
- **其余调用方**：无详情 `403`。

非法 `kind` 返回 `400`，存储故障返回 `503`。服务端口与 [`ControlService.documents`](../integration/checks.md#changing-policies-from-your-code) 同样提供。

### 查找未完成的变更 {#finding-open-changes}

`GET /changes` 按 `document=<key>`、非终态 `state=<STATE>`（`DRAFT`、`CHECKED`、`SHADOWING`、`AWAITING_APPROVAL`、`READY`、`CONFLICTED`）或两者查询未完成变更（至少传其一；`limit` 1–200，默认 50；`after` 传上一页的 `next`）：

```json
{
  "changes": [
    {
      "id": "0SVoMJp7Q4G00",
      "key": "tenant:acme",
      "state": "CHECKED",
      "kind": "PUBLISH",
      "author": { "tenant": "acme", "principal": "alice" },
      "note": "Let auditors read orders",
      "createdAt": "2026-11-20T09:00:00Z",
      "updatedAt": "2026-11-20T09:00:02Z"
    }
  ],
  "next": null
}
```

每项摘要（`contract/control/change-summary.json`）对应 `GET /changes/{id}` 同名字段（无法解码的记录以 `id`、`key` 和 `state: "UNREADABLE"` 列出）。仅返回调用方在 `GET /changes/{id}` 下可见的变更（本人提议或对文档有 `cosec:read`，且满足租户隔离）。

按状态查询在读存储前先鉴权：租户主体只扫本租户；平台主体扫描其持有层 `cosec:read` 的层（`doc/tenant`、`doc/app`、`doc/platform`）；其余返回无详情 `403`。单次请求最多扫描四页底层记录，因此返回空页或短页但 `next` 非 `null` 时尚未结束，需继续翻页直至 `next` 为 `null`。`state` 游标以未加密的 base64url 编码扫描位置（文档与变更 id），因此无 `cosec:read` 的租户主体解码 `next` 可获知本租户未完成变更数量与 id（按 id 读取仍返回 `404`）。按文档查询只读该文档的未完成变更。

### 列表游标 {#listing-cursors}

`next` 是无状态、不过期、URL 安全（`A-Z a-z 0-9 - _`）的 base64url 令牌，可在任意控制面主机原样传回 `after`（`contract/control/cursor.json`）。请勿依赖其内部格式（仅为编码，未加密）。无法解码或跨列表/跨 `kind` 混用的游标返回 `400`。

未完成变更保存在专用 Redis 集合中（[存储](../operations/storage.md#redis-keys)）。若存储的未完成变更索引尚未初始化，`GET /changes` 会返回 `503`，直到运行 `cosec-migrate repair-references` 完成修复。

## 在影子模式中试运行变更 {#trying-changes-in-shadow-mode}

`POST /changes/{id}:shadow` 暂存 `CHECKED` 变更并开启影子窗口。数据面实例（启用 `cosec-cocache` 与 `cosec.authorization.shadow.*`，默认采样 10 %）用候选文档对采样请求再求值一次，不影响真实决策。候选只在读取其文档的请求上、且仅由安装了候选基准修订的实例比较。租户候选按发布后实际会读取的应用文档集合比较（含新增或移除的应用文档的读/编译失败）；基准文档读不到时报告 `BASE_MISMATCH`。

| 结果 | 含义 |
|---|---|
| `SAME` | 决策与命中语句完全一致。 |
| `BY_CHANGED` | 决策一致，但命中语句不同。 |
| `OBLIGATIONS_CHANGED` | Permit 与语句一致，但匹配的限流规则不同。 |
| `BECAME_DENIED` | 线上无法决策，候选拒绝。 |
| `WIDENED` | 线上未允许，候选允许。 |
| `NARROWED` | 线上允许，候选不允许。 |
| `BECAME_INDETERMINATE` | 线上非 Indeterminate，候选变为 Indeterminate（非外部属性缺失所致）。 |
| `CANDIDATE_INDETERMINATE` | 候选读取了线上请求未获取的外部属性（影子求值不拉取外部属性）。 |
| `CANDIDATE_ERROR` | 实例无法编译/求值候选，或无法读取候选新引入的应用文档。 |
| `BASE_MISMATCH` | 实例安装的是其他基准修订（不计样本）。 |

**窗口关闭条件**：
- **立即阻塞**：任意实例上报 `CANDIDATE_ERROR` —— 变更永不可发布，请放弃。
- **通过**：满 `cosec.control.shadow.min-duration`（15 分钟）、非 `BASE_MISMATCH` 样本达 `cosec.control.shadow.min-samples`（1,000），且所有存活影子实例均已确认窗口。
- **证据不足**：达到 `cosec.control.shadow.max-duration`（24 小时）仍未满足样本、确认或无消失实例要求。

**存活实例确认与消失上报方**：
- 各实例发现新暂存窗口后，会在请求路径之外主动编译候选（每轮最多花一个上报间隔编译，先到先编），即使本机尚无该文档流量，并在周期状态（默认每 10 秒）中确认。若实例的 `AttributeProvider` 与控制面不一致，会立即上报 `CANDIDATE_ERROR` 阻塞窗口。
- **存活**指最近一分钟内写过状态（关闭影子或使用自定义 `CandidateSource` 的实例声明不参与影子，无需等待；无法解码的状态在 1 分钟内仍计为存活并阻塞通过）。未确认实例会记录日志 `Shadow window <w> of change <c> is waiting for the acknowledgement of [<instances>]` 并列在 `shadow.waitingFor`（`The staged list cannot be read` 与上升的 `cosec.shadow.staged.age` 提示读取异常；见[可观测性](../operations/observability.md#metrics)）。
- 曾上报过窗口的实例必须持续上报直至关闭；若报告消失，窗口记日志 `Shadow window <w> of change <c> is waiting for [<instances>]`，到期以*证据不足*关闭并在 `vanished` 中列出。
- 控制面维护任务每 1/15 `shadow.min-duration`（默认 1 分钟，单台控制面执行，先查最久未查）巡检未关闭窗口（截断时记 `looked at <k> of <n> windows`；不可读的影子记录每小时至多警告一次）。关闭后变更转入 `READY`、`AWAITING_APPROVAL` 或 `CONFLICTED`（头已移动）。
- 候选撤回时实例补写最后一次报告（8 天后过期）；撤回从不影响后续占槽的其他变更。纯限流变更在影子窗口中无决策差异。

**跳过影子**：`POST /changes/{id}:skip-shadow`（需传 `reason` 与 `cosec:skip-shadow`；`cosec:tenant-admin` 仅在本租户持有）直接进入 `READY` 或 `AWAITING_APPROVAL`（不绕过审批，也不校验各主机属性提供者一致性）。break-glass 变更不走影子窗口。

### 抢占被占用的暂存槽 {#taking-a-busy-slot}

暂存槽被占用时，常规变更需等待（`409`），但两类紧急变更可直接抢占：

- **生效中 break-glass 的吊销**：对未到期 break-glass 绑定总是立即抢占。仅另一条生效中 break-glass 吊销可抢占它，且仅作者可放弃它。已过期绑定的吊销按普通变更排队。若吊销在 `READY` 卡住（如 `REQUIRED` 监听器存储宕机），重新发起吊销或调用 `POST /changes/{id}:publish` 即可完成（无权读取卡住变更的吊销人用新变更抢占）；并发吊销遇 `CONFLICTED` 时在绑定仍生效期间自动重试最多 3 次。`DELETE /break-glass/{bindingId}` 仅在绑定停止生效后返回 `200`，不存在返回 `404`，非 break-glass 绑定或未决冲突返回 `409`（`404` 与普通绑定不创建变更）。`REQUIRED` 监听器存储不可用时，可改用 `TokenRevoker.revokeSubject` 吊销该主体令牌。
- **纯收窄变更**（由持有 `cosec:skip-shadow` 者暂存或跳过影子）：每个操作都必须是删除纯 ALLOW 策略的绑定、取消纯 ALLOW 可附加策略的可附加标志且语句不变，或新增纯 DENY 策略及其绑定。删除/取消附加 DENY、替换现有条目或触及租户与平台同名策略的操作一律排队。

（黑名单拉黑在请求时生效，不修改文档也不占槽；见[黑名单](../guide/security-model.md#blacklist)。）

被抢占的变更标为 `CONFLICTED`、撤回候选并记 `FAILED` 事件（`preempted by <change>`）；标记失败则返回 `503`（或记 `conflicted by <change>, which did not take the slot`）。修订已入链的 `READY` 占槽者会先被结算为 `PUBLISHED` 再让槽。发布在 `PUBLISHING` 前与写头前两次核对占槽（失槽记 `another change took the staging slot before the head write`，头动记 `the document moved before the head write`）；最后一次写存储的极窄竞态下，抢占者随后在移动的基准上正常冲突。

## 审批 {#approval}

任何人不能授予超出自身权限的访问。检查变更时，授出分析将每项新增或放宽的授权与作者有效权限比对，无法证明包含的记为*升级*：

| 原因 | 含义 |
|---|---|
| `NOT_COVERED` | 作者持有的单条 ALLOW 均无法证明包含该授权。 |
| `DENY_OVERLAP` | 约束作者的某条 DENY 可能与该授权重叠。 |
| `CROSS_TENANT` | 作者不在该文档所属租户中。 |
| `UNRESOLVED` | 新增或修改的绑定指向任何文档都未定义的策略。 |
| `ANONYMOUS` | 在默认租户 `(0)` 中授予 `Anyone`（波及匿名调用方）。 |
| `UNREADABLE` | 受影响的应用文档不可读，或全应用授权时应用列表尚不完整（[存储](../operations/storage.md#publishing-through-the-control-plane)）。 |
| `TOO_LARGE` | 分析触及比较上限（400 万次）、80,000 片段上限或 200 语句分组上限（见下）。请拆分变更；未改动的策略/语句几乎不占成本。 |
| `NOT_ANALYZED` | 非信任根写入 `platform`/`app:*`、删除其中的 DENY（每条策略或绑定一项）或修改租户 `boundary`。 |
| `TENANT_BINDINGS` | 伴随应用文档 `NOT_ANALYZED` 的参考项：通过反向引用索引统计绑定了被放宽权限策略的租户数上限及前 20 名（`tenants binding [<policy>] in app <app>`）。不替代 `NOT_ANALYZED`，其自身变化也不会令已有审批失效。 |
| `BREAK_GLASS` | 新增或修改 break-glass 绑定（始终需第二人审批）。 |
| `DETECTION_TIMED_OUT` | 仅在发布后 `REVIEW_NEEDED` 事件中出现，表示重分析超时。 |
| `ROLE_CLASS` | [角色类](#the-role-class)解除 `CROSS_TENANT`/`NOT_COVERED`/`DENY_OVERLAP` 后的参考记录，无需审批。 |
| `UNKNOWN` | 较新版本写入的未知原因（永不作纯参考项）。 |

**分组与上界**：授出分析按“（策略语句，原因）”分组。`subject` 含语句位置（`<policy>[<index>]` 或 `<policy> (does not resolve)`）、原因、片段数与片段 SHA-256；`detail` 附前 3 条截断至 256 字符的示例。超出 200 条语句归入一条带计数和摘要的 `TOO_LARGE`。审批绑定精确的 `subject` 列表，片段任何增删改都需要重新审批。

**作者权限求值规则**：
- 以本次请求凭证为准：带角色上限的 API key 忽略点名主体的 ALLOW 与附加策略，但保留其 DENY；break-glass 绑定从不计入授权能力。
- 令牌 `attributes` 的任意 JSON 类型均按文本比较（`true`、`3`），与数据面一致。
- 带 `expiresAt` 的绑定只覆盖到期不晚于它的授权（否则以短缺 `EXPIRY` 升级；将策略改为可附加也会升级）。
- 租户与平台同名策略保守按二义处理（不授予权限，且对作者按全拒绝 DENY 计）。
- 读取应用列表中的全部应用文档以检查作者 DENY（读不到则报 `UNREADABLE`；运行 `cosec-migrate repair-references` 补全列表前，所有 `app: "*"` 绑定与附加策略均报 `UNREADABLE`）。
- 删除与平台同名的租户策略按“将平台策略授予既有租户绑定/附加”分析。
- 租户可单人删除自身 DENY；在 `platform` 或 `app:*` 删除 DENY（含 `removeRole` 或缩减 `putRole`）记为 `NOT_ANALYZED`（吊销 break-glass 除外）。

**信任根与工作负载规则**：
- 对文档持有 `cosec:approve` 的 `(platform)` 主体为**信任根**（默认跳过分析；开启 `cosec.control.approval.four-eyes=true` 后同样分析且需另一平台主体审批）。获授本租户 `cosec:approve` 的租户主体可审批他人变更，但自身变更仍需分析。租户 `boundary` 仅平台主体可设置、审批、驳回或放弃。
- **工作负载永不是信任根，也永不能审批**（`403`）：凭证 `kind` 非 `person`（API key、`ControlCaller.service`、自定义工作负载认证器）一律视为工作负载，与 `method` 无关（[认证器](../architecture/extending.md#authenticators)）。
- **分析边界**：平台写入租户文档的 DENY 仅具劝告性（租户管理员可删除——强制约束请用平台 `boundary` 或平台/应用文档）；带 `subject.id` 条件的 `Anyone` DENY 只限制执行、不限制授权（个人限制请直接绑定该主体）；关闭 four-eyes 时信任根不经分析。

**审批与驳回**：
- 另一位持有 `cosec:approve` 的自然人携带评审过的 `candidate` 摘要调用 `POST /changes/{id}:approve`（摘要不符返回 `409`；作者不可自审；`:reject` 附 `reason` 终止变更）。
- 审批必须使用带 id 的 `PERSON` 凭证（否则 `403`），有效期为 `cosec.control.approval.expire-after`（72 小时）且仅对该候选有效，记录审批人凭证 `id`（`jti`）、`issuedAt`（`iat`）和 `kind`（`PERSON`/`WORKLOAD`）。
- 发布时仅认 `kind = PERSON` 且带凭证 id 的审批（缺 `kind` 的旧审批报 `APPROVAL`：`the approval does not say its approver was a person: approve the change again`，需重审）。若审批人令牌或主体在发布前被吊销，审批作废（无 `issuedAt` 的凭证遇到任意主体吊销即作废；访问令牌过期后需用 `TokenRevoker.revokeSubject`）。此处吊销读取失败即拒绝返回 `503`（保留审批待恢复）；`cosec.jwt.token-validity.refresh` 不得短于 `cosec.control.approval.expire-after`，否则启动失败。
- 对 `MembershipProvider` 审批人，发布时同时检查“审批时与当前角色的交集”及“当前全部成员关系”，确保新增角色上的 DENY 能使审批作废。
- break-glass 审批先经 `REQUIRED` 变更监听器落盘。`GET /changes/{id}` 只展示审批人、时间与对象，从不暴露凭证、成员关系或属性。

### 角色类 {#the-role-class}

为了让外部 IAM 或角色同步服务无需人工逐条审批即可写入租户角色，可在租户文档上为其授予 `cosec:manage-roles`：

- **适用范围**：仅限租户文档且全部操作均为 `putRole` 或 `removeRole` 的变更。含任何其他操作，或涉及平台/应用文档，一律走完整分析。
- **排除控制面应用**：绝不涵盖 `cosec.control.app-id` 的角色（写入、替换、删除均不行）或无应用角色；治理角色始终由人审批。
- **解除范围**：仅解除 `CROSS_TENANT`、`NOT_COVERED` 和 `DENY_OVERLAP`，并在原处记录一条参考性 `ROLE_CLASS`。不确定性升级（`UNREADABLE`、`UNRESOLVED`、`TOO_LARGE` 等）仍需人工审批。
- **完整鉴权与发布重检**：`cosec:write`、`cosec:grant` 及 `:publish` 重分析照常执行——发布前收回 `cosec:manage-roles` 会令变更退回 `AWAITING_APPROVAL`。

安全性由文档格式本身兜底：租户角色只能为本租户成员派生指向应用文档已审 `perm:` 策略的绑定（不可写 `"*"`），租户隔离将其限制在本租户内，租户[边界](./language.md#boundaries)框住一切允许。

## 发布与回滚 {#publishing-and-rolling-back}

`POST /changes/{id}:publish` 发布 `READY` 变更。务必检查响应中的 `state` —— 即使发布重检使其退回 `CONFLICTED`、`DRAFT` 或 `AWAITING_APPROVAL`，接口仍返回 `200`（仅 `PUBLISHED` 代表发布成功）。

若影子窗口出现 `WIDENED`、`NARROWED`、`BECAME_INDETERMINATE`、`BECAME_DENIED`、`OBLIGATIONS_CHANGED`，或以证据不足关闭，发布请求体必须确认精确的非零计数，否则返回 `428`：

```json
{ "ack": { "window": "<window id>", "counts": { "SAME": 4180, "NARROWED": 3 } } }
```

**防自锁检查（`V4`）**：对 `platform`、`tenant:(platform)` 或控制应用文档的变更，会按操作者当前请求与该文档上的 `cosec:publish` 做模拟求值。会锁死操作者时，提议给出 `V4` `WARNING`，发布返回 `422` 除非请求体显式传 `"lockout": true`（记入变更与确认人）。仅在操作者有权读取定义该策略的文档时才点名决策语句。局限：只检查发布者当前请求（不涵盖其他运维、未来过期、时间窗口、IP 变化、`ext.*` 属性，也不检查租户文档）。真发生锁死时用 [`cosec-migrate restore`](../operations/storage.md#recovering-from-a-lock-out) 恢复。

**发布重检与幂等结算**：
- 以发布者身份在当前文档上重检条目权限、授出分析与审批（有效、未过期、匹配候选、非作者亦非发布者、审批人仍按原凭证约束持有 `cosec:approve`）。审批失效退回 `AWAITING_APPROVAL`；头或槽变化转 `CONFLICTED`；编译失败转 `DRAFT`。
- 幂等恢复：写头成功但后续结算失败时返回 `503`（非 `409`）；重试 `:publish`（即使对已 `PUBLISHED` 或此前误标 `EXPIRED` 但修订已在链上的变更）会完成结算并释放槽位，不产生新修订；过期巡检也会把修订已生效的变更结算为 `PUBLISHED`。
- 写头只对目标文档自身做 CAS。若其他被读文档在最后检查与写头间移动，发布后重分析会记录 `HEADS_MOVED` 或 `REVIEW_NEEDED` 而保留已发布修订（[一次发布比较什么](../operations/storage.md#what-a-publish-compares)）。

**回滚**：用 `{"revision": 11, "note": "..."}` 调用 `POST /documents/{key}:rollback` 会提议一条 `ROLLBACK` 变更，经由完整校验、影子、审批与发布流程将文档恢复至目标修订（恢复 `onMissing: "nomatch"` DENY 时同样需要新的 `confirmations`）。修订保留策略见[存储](../operations/storage.md)。

### 传播 {#propagation}

`GET /documents/{key}/revisions/{revision}/propagation` 汇总各 `cosec-cocache` 进程每数秒上报的状态，展示修订到达进度（发布不等待传播）：

```json
{ "revision": 5, "installed": 3, "holding": 3, "recent": 50, "unknown": 0, "asOf": "2026-11-20T09:00:04Z" }
```

`recent` = 最近一分钟内上报的实例数；`holding` = 其中持有该文档任意修订的实例数；`installed` = 已装入 `revision` 或更新修订的实例数；`unknown` = 独立常驻记录缺失或不可解码的近期实例数。`installed == holding` 且 `unknown == 0` 即同步完成（`holding == 0` 表示暂无实例缓存该租户文档，首个请求会直接拉取最新修订）。实例在下次写状态前更新常驻记录；控制面主机至多每 5 秒读取一次（`asOf`），读取失败返回 `503`（不返回陈旧数据）。判断影子窗口通过只读小状态，不读常驻记录。

### 存储的读方 {#instances}

`GET /instances`（需平台读权限，服务端口不开放）列出最近一小时上报过状态的每个 `cosec-cocache` 进程（`contract/control/instances.json`），便于滚动升级观测：

```json
{
  "instances": [
    { "instance": "gateway-7c9f.k2", "release": "8.1.2", "formatLevel": 1, "at": "2026-11-20T09:00:01Z", "live": true, "shadows": true },
    { "instance": "iam-0.m4", "formatLevel": 1, "at": "2026-11-20T08:20:13Z", "live": false, "shadows": false }
  ],
  "unreadable": [],
  "releases": { "8.1.2": 1, "unknown": 1 },
  "asOf": "2026-11-20T09:00:04Z"
}
```

`live` 表示状态写于 `asOf` 前 1 分钟内。未上报 `release` 的旧主机及状态无法解码的 `unreadable` 均计入 `releases.unknown`。当一小时内存在多个版本且版本集合变化时，控制面主机记日志 `Instances of <n> release(s) read this store in the last hour: ...`，并上报指标 `cosec.control.instances.releases`（[可观测性](../operations/observability.md#metrics)）。缓存周期同 `propagation`（至多 5 秒）。

## 访问审查 {#access-reviews}

`POST /analyze` 查询在指定租户中谁可能被允许或拒绝对某资源执行某动作：

```json
{ "query": { "tenant": "acme", "app": "order", "space": "team-a", "action": "order:read", "resource": "order/42" } }
```

返回 `allows` 和 `denies`，列出 `platform`、目标租户及（给出 `app` 时）该应用文档中匹配的绑定，含文档、授予对象、应用、空间、策略与语句序号：

- `conditional` 标记带条件的语句/策略或带 `expiresAt` 的绑定（不求值）。
- `breakGlass` 标记平台 break-glass 绑定（在 `(platform)` 审查中作为 `cosec:root` 的允许项附 `expiresAt` 列出）。
- 省略 `app` 或 `space` 匹配任意应用或空间的绑定。
- 调用方无权 `cosec:read` 的文档（含目标租户）计入 `hidden`，指向其中的绑定归入 `opaque`（`cosec:analyze` 仅允许提问，不泄露无权读取的绑定）。内置控制面策略（`cosec:platform-admin`、`cosec:tenant-admin`、`cosec:tenant-viewer`）始终展开其语句而不计入 `opaque`（租户内置策略标为 `conditional`）。
- 不包含附加策略（取决于各主体成员关系）。绑定按引擎规则过滤租户（例如平台给 `principal:globex/bob` 的绑定不会出现在 `acme` 审查中）。

## CI 中的策略 {#policies-in-ci}

先用 [JSON Schema](./language.md#json-schema) 校验，再用 `cosec-document` 编译：

```kotlin
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.PolicyDocumentCompiler
import java.io.File

val platform = PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", File("platform.json").readBytes())
val acme = PolicyDocumentCodec.decode(DocumentKind.TENANT, "acme", File("tenant-acme.json").readBytes())
// 使用平台的 limits 与声明属性，与控制面检查一致。
val compiler = PolicyDocumentCompiler.forPlatform(platform)
compiler.validate(platform)
compiler.validate(acme)
compiler.checkReferences(acme, platform)
```

`decode` 抛出 `SnapshotFormatException`，`validate` 抛出 `DocumentCompileException`（附全部错误与 JSON 路径）。

### 测试决策 {#testing-decisions}

`cosec-testkit` 在 JUnit 单元测试中用真实授权引擎断言场景：

```kotlin
dependencies {
    testImplementation("me.ahoo.cosec:cosec-testkit")
}
```

按 `cosec-migrate convert` 布局存放文档，并配一场景一 JSON 文件：

```text
src/test/resources/policies/
  documents/
    platform.json
    apps/order.json
    tenants/acme.json             id 经过 URL 编码：(0) 为 tenants/%280%29.json，"acme west" 为 tenants/acme+west.json
  scenarios/
    a-reader-reads-an-order.json
    nobody-deletes-an-order.json
```

```kotlin
import me.ahoo.cosec.testkit.PolicyTestKit
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Path

class PolicyTest {
    private val kit = PolicyTestKit.load(Path.of("src/test/resources/policies/documents"))

    @TestFactory
    fun policies(): List<DynamicTest> = kit.tests(Path.of("src/test/resources/policies/scenarios"))
}
```

示例场景：

```json
{
  "description": "A reader of acme reads an order",
  "credential": { "tenant": "acme", "id": "alice", "roles": ["reader"] },
  "request": { "action": "order:read", "resource": { "type": "order", "id": "1" } },
  "expect": { "decision": "Permit" }
}
```

```json
{
  "description": "The deny wins over the reader's role",
  "credential": { "tenant": "acme", "id": "alice", "roles": ["reader"] },
  "request": { "action": "order:delete", "resource": { "type": "order", "id": "1" } },
  "expect": {
    "decision": "Deny",
    "by": {
      "policy": "no-delete",
      "statement": 0,
      "name": "orders are never deleted",
      "via": { "binding": "g:no-delete", "document": "tenant" }
    }
  }
}
```

严格防误过：`load` 在遇到编译错误、缺少 `platform.json`、`platform.json`/`apps/`/`tenants/`/`report.json` 以外的额外文件/目录、`apps/` 或 `tenants/` 内的非 `.json` 文件、缺少 `report.json` 的缩短文件名，或场景引用了非空 `tenants/`/`apps/` 中不存在的租户/应用且未写 `withoutDocument`（默认租户 `(0)` 可缺省）时均直接失败。无 `.json` 场景文件时 `tests` 失败。另提供 `check(file)`、`check(name, json)`、`evaluate(json)`（其 `describe()` 与 `expect` 同语法）以及接受 JSON 字符串的 `PolicyTestKit.of(platform, apps, tenants)`。

| 场景字段 | 含义 |
|---|---|
| `description` | 自由文本。 |
| `credential` | 必填：`tenant` 与 `id`（均必填）、可选 `roles`、`policies`、`attributes`；匿名调用方写 `{"anonymous": true}`。 |
| `membershipProvider` | 与 `credential` 按管道规则合并：按空间分组的 `roles`（`{"": ["reader"]}`）与 `attachments`，或 `{"fails": "message"}`。 |
| `request` | 必填：`action`、`resource`（`type`、`id`；拒绝 `attributes`），可选 `space`、`hostApp`、`time`（ISO 时刻）、`ip`、`device`、`blocked`、`headers`、`attributes`（`request.attributes.*`）。 |
| `withoutDocument` | `["tenant"]`、`["app"]` 或两者，声明有意在缺少文档的租户/应用中求值。 |
| `expect` | 必填 `decision`（`Permit`、`Deny`、`Indeterminate`、`Rejected` 或 `InvalidRequest`），可选 `by`（隐式拒绝为 `null`）、`cause`、`reason` 或 `refused`（`action`、`resource` 或 `header`）。仅比较写出的字段；拼错字段直接报错。 |

`http.origin.host` 与 `http.referer.host` 从 `headers` 派生（ASCII 小写），`http:HEAD` 按 `http:GET` 求值，HTTP 路径做规范化，管道 `400` 情形（小写 HTTP 方法、点段、被读取的冲突重复请求头）返回 `InvalidRequest`。不运行限流与路由映射；仅编译 `platform.json` 中声明的 `ext.*`（按不可用走 `onMissing`——依赖外部提供者请用 [`simulate`](#simulating-a-request)）。公开 API 不暴露任何 Jackson 类型。

### 用真实管道测试代码 {#testing-your-code-against-a-real-pipeline}

`PipelineFixture`（同 `PolicyTestKit` 标为 `@ExperimentalCoSecApi`）基于你的文档组装真实 `Pipeline`，用于测试 HTTP 状态码、problem 响应、`SecurityContext`、路由映射、限流与自定义 `DecisionListener`：

```kotlin
@file:OptIn(ExperimentalCoSecApi::class)

import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.testkit.PipelineFixture
import org.junit.jupiter.api.Test
import java.nio.file.Path

class OrderPermissionsTest {
    private val reader = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))

    @Test
    fun `a reader may read`() = runBlocking<Unit> {
        PipelineFixture.load(Path.of("src/test/resources/policies/documents")).use { fixture ->
            val request = fixture.request("GET", "/orders/1", reader)
            check(fixture.evaluate(request).status == 200)
            // 已放行请求的处理器上下文；后续检查走同一管道。
            val context = fixture.securityContext(request)
            check(AuthorizationChecker(fixture.pipeline).check(context, "http:DELETE", "/orders/1").not())
        }
    }
}
```

请使用 `runBlocking<Unit>`，避免 JUnit 因测试方法返回非 `Unit` 断言值而静默跳过。

核心能力：
- **构建**：`PipelineFixture.load(dir)` 或 `PipelineFixture.of(platform, apps, tenants, routes, listeners, rateLimiter, authenticator)`（编译错误立即失败；用毕关闭）。传入自定义 `authenticator` 可保留自有凭证体系（此时 `fixture.authorization(...)` 与 `fixture.request(..., principal)` 会抛异常）。
- **`PipelineFixture.Principal(id, tenant, roles, policies, app, attributes)`**：模拟已认证令牌（默认租户 `(0)`、`role`/`role@space`、附加策略、凭证应用、`subject.attributes.*`；非 API key，无角色上限或 break-glass 排除）。省略即为匿名请求。
- **路由映射、限流、监听器与生命周期**：传入 `RouteMapCodec.load(...)` 启用业务动作，传入 `LocalRateLimiter(clock = { now })` 控制时间窗口（默认自带 `LocalRateLimiter`），传入自定义 `DecisionListener`（`REQUIRED` 在 `evaluate` 返回前执行，`BEST_EFFORT` 在关闭时刷完）。调用 `end(context)` 模拟响应结束后的上下文回收（[代码中的检查](../integration/checks.md#how-a-check-relates-to-the-request-pipeline)）。
- **故障测试**：`PipelineFixture.unreadable(routes, listeners)` 模拟存储不可读（全部返回 `503 unavailable`），验证路由失败即拒绝。
- **网关头（`IdentityHeader`）**：为 `cosec.pipeline.mode=gateway` 服务生成转发的 `CoSec-Identity` —— `forSubject(...)` 表示自然人令牌，`forWorkload(...)` 表示工作负载（不可审批、非信任根、无 break-glass）。**请为每个请求现造请求头**：超过 `cosec.pipeline.identity.max-age`（`60s`）+ `cosec.authentication.revocation.skew`（`5s`）的头无论 `validFor` 多长都会被拒为 `401 token-expired`（可传 `clock` 测试过期；见[网关之后的服务](../integration/web.md#services-behind-the-gateway)）。
- **真实令牌**：`PermittedRequest.withToken(token, verifier, revocations)` 必须显式传入 `RevocationReader`（未吊销测试传 `RevocationReader.NONE`；无效、过期或已吊销令牌抛出 `IllegalArgumentException`）。

### 测试你的应用 {#testing-your-application}

读取 `SecurityContext` 的代码要求上下文由 CoSec 管道签发（手工构造或 mock 的上下文会被拒绝，避免测试静默退回匿名）。`PermittedRequest`、`IdentityHeader` 与 `CoSecTestBindings` 为稳定 API，无需 opt-in：

| 工厂方法 | 适用场景 | 上下文内容 |
|---|---|---|
| `PermittedRequest.forSubject(subject, tenant, app, space, roles)` | `enforce` 模式下的已认证调用方 | 同 `PipelineFixture.securityContext`：`subject.method` = `testkit`，无会话，`forwardedIdentity` = `null` |
| `PermittedRequest.withIdentity(header)` | `gateway` 模式服务，配合 `IdentityHeader` | 身份网关解码后的上下文，填充 `forwardedIdentity` |
| `PermittedRequest.withToken(token, verifier, revocations)` | 依赖真实令牌会话的代码（如租户切换） | `TokenAuthenticator` 构造的上下文 |

`CoSecTestBindings`（`me.ahoo.cosec.testkit.webflux` 或 `me.ahoo.cosec.testkit.webmvc`，需测试 classpath 含对应 Web 适配器）用于在测试中绑定上下文，并拒绝手工构造或已结束的上下文：

```kotlin
dependencies {
    testImplementation(platform("me.ahoo.cosec:cosec-bom:<version>"))   // 或现有 BOM
    testImplementation("me.ahoo.cosec:cosec-testkit")
}
// 不用 BOM 时：testImplementation("me.ahoo.cosec:cosec-testkit:<version>")
```

**在 CoSec 过滤器之后测试处理器**（对应 `TestingYourWebFluxApplicationTest` 与 `TestingYourWebMvcApplicationTest`）：

```kotlin
@file:OptIn(ExperimentalCoSecApi::class)   // 仅用于 PipelineFixture 与 Pipeline.behindGateway

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.testkit.IdentityHeader
import me.ahoo.cosec.testkit.PermittedRequest
import me.ahoo.cosec.testkit.PipelineFixture
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings   // Spring MVC 为 me.ahoo.cosec.testkit.webmvc.CoSecTestBindings

// WebFlux：真实过滤器后加载工具包文档与主体
PipelineFixture.of(tenants = mapOf("acme" to documents)).use { fixture ->
    val client = WebTestClient.bindToRouterFunction(routes)
        .webFilter<WebTestClient.RouterFunctionSpec>(CoSecTestBindings.filter(fixture.pipeline))
        .build()
    val alice = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))
    client.get().uri("/orders/1").header("Authorization", fixture.authorization(alice)).exchange()
        .expectStatus().isOk
    client.get().uri("/orders/1").exchange().expectStatus().isUnauthorized
}

// Spring MVC（网关之后的服务）：身份网关 + 转发头
val mvc = MockMvcBuilders.standaloneSetup(Orders())
    .addFilters<StandaloneMockMvcBuilder>(CoSecTestBindings.filter(Pipeline.behindGateway()))
    .setCustomArgumentResolvers(SecurityContextArgumentResolver())
    .build()
mvc.get("/orders/1") { header(IdentityHeader.NAME, IdentityHeader.forSubject("alice", "acme")) }
    .andExpect { status { isOk() } }
```

**`gateway` 模式下的 Spring Boot 测试**：自动配置要求设置 `cosec.pipeline.identity.only-gateway-can-reach=true` 才允许启动。测试中请使用 `IdentityHeader.ONLY_GATEWAY_CAN_REACH`（切勿复制到生产配置；见[网关之后的服务](../integration/web.md#services-behind-the-gateway)）：

```kotlin
@SpringBootTest(properties = [IdentityHeader.ONLY_GATEWAY_CAN_REACH])   // 或 @TestPropertySource(properties = [...])
class OrdersServiceTest
```

编程式启动应用时同理：

```kotlin
SpringApplicationBuilder(OrdersApplication::class.java).properties(IdentityHeader.ONLY_GATEWAY_CAN_REACH)
runApplication<OrdersApplication>("--" + IdentityHeader.ONLY_GATEWAY_CAN_REACH)
mapOf(IdentityHeader.ONLY_GATEWAY_CAN_REACH_KEY to "true")
```

**单元测试读取调用方的函数**：

```kotlin
val alice = PermittedRequest.forSubject("alice", tenant = "acme", roles = setOf("reader"))
// WebFlux：Reactor 上下文或 exchange
StepVerifier.create(CoSecTestBindings.withSecurityContext(currentUser(), alice)).expectNext("alice").verifyComplete()
CoSecTestBindings.bind(exchange, alice)
// WebFlux 协程：注入协程的 Reactor 上下文，挂起等待的 Mono 均可读取
val user = CoSecTestBindings.withSecurityContext(alice) { currentUser().awaitSingle() }
// Spring MVC：CoSecSecurityContextHolder（执行后自动恢复）或 HttpServletRequest
CoSecTestBindings.withSecurityContext(alice) { currentUser() }
CoSecTestBindings.bind(request, alice)
```

**下一步：** 把测试过的策略发布到存储中，见[存储](../operations/storage.md)。
