---
title: "角色权限"
description: "在应用文档中描述应用的权限，并按应用和空间把它们授予角色。"
---

# 角色权限 {#role-permissions}

面向通过角色而非逐个主体策略来管理访问的产品团队与管理员。本指南介绍应用如何一次性声明权限、如何把权限授予角色，以及授权如何限定在特定应用和空间内。字段语法定义见[策略语言](./language.md)。

每个应用发布一份**应用文档**：包含权限目录、权限策略，以及授予这些权限的角色和角色绑定。目录条目可以内联定义简单权限（[简写权限](#short-form-permissions)），[角色](#roles)把一组权限归于一个 id。主体的令牌（或 `MembershipProvider`）声明它在哪些空间持有哪几个角色；请求获得的权限来自角色绑定授予其在请求空间中所持角色的权限。租户也可以在自己的租户文档中添加自定义角色和绑定。

## 应用文档 {#app-documents}

应用 `order` 的应用文档键为 `app:order`。它包含[目录](#permission-catalogs)、[权限策略](#permission-policies)、[角色](#roles)和[角色绑定](#granting-permissions-to-roles)，也可包含[限流规则](./rate-limiting.md)；它不定义其他类型的策略，除角色外也不绑定任何其他授予对象。

```json
{
  "schema": 2,
  "revision": 1,
  "publishedAt": "2026-11-01T08:00:00Z",
  "catalog": {
    "groups": [
      {
        "name": "order",
        "description": "Orders",
        "permissions": [
          { "id": "read", "name": "Read orders" },
          { "id": "ship", "name": "Ship orders" }
        ]
      }
    ]
  },
  "policies": [
    {
      "id": "perm:order/read",
      "statements": [{ "name": "read", "effect": "allow", "action": "order:read" }]
    },
    {
      "id": "perm:order/ship",
      "statements": [{ "name": "ship", "effect": "allow", "action": "order:ship", "resource": "order/{orderId}" }]
    }
  ],
  "bindings": [
    {
      "id": "viewer-read",
      "subject": { "role": "viewer" },
      "app": "order",
      "space": "*",
      "policy": "perm:order/read"
    },
    {
      "id": "clerk-ship",
      "subject": { "role": "clerk" },
      "app": "order",
      "space": "*",
      "policy": "perm:order/ship"
    }
  ]
}
```

当主体在请求空间中至少持有一个角色，或租户文档将该应用的某个权限策略绑定给 `Anyone` 或某个主体时（[租户的角色绑定](#tenant-role-bindings)），请求才会读取对应的应用文档。应用由凭证声明，当宿主也声明了应用时两者必须一致（网关路由元数据 `cosec-app-id`，否则为 `cosec.authorization.scope.app-id`；见[应用](../integration/authentication.md#apps)与[信任边界](../guide/security-model.md#trust-boundaries)）。未携带应用的请求不读取任何应用文档，因此没有任何应用角色绑定会生效。

## 权限目录 {#permission-catalogs}

`catalog` 将应用的权限按命名分组列出，供管理控制台展示和选择（[字段](./language.md#catalogs)）。带有 `action` 的条目同时内联定义该权限（[简写权限](#short-form-permissions)）；不带 `action` 的条目仅用于展示，不参与求值，CoSec 也不要求它存在对应策略。分组上的 `spaced` 控制其下简写权限生效的空间范围。

## 权限策略 {#permission-policies}

每个权限都是名为 `perm:<appId>/<permission>` 的策略（例如 `perm:order/read`）。其语句写法与其他策略一致，但受三条约束：

- 只有应用自身文档可以定义其权限策略，且应用文档中的所有策略都必须是权限策略。
- 权限策略不可附加，只能通过绑定到达。
- 平台文档和租户文档不得定义权限策略。

## 把权限授予角色 {#granting-permissions-to-roles}

应用文档中的角色绑定将策略授予角色：

| 字段 | 在应用文档中 |
|---|---|
| `subject` | `{"role": "<roleId>"}` 表示任意租户中的该角色，`{"role": "<roleId>", "tenant": "<tenantId>"}` 表示指定租户中的该角色。 |
| `app` | 应用自身的 id 或 `*`。限定到其他应用无法编译。 |
| `space` | 空间 id、`""`（默认空间）或 `*`（任意空间）。 |
| `policy` | 该应用的权限策略或平台策略。引用其他应用的权限策略无法编译。 |

角色 id 按精确字符串匹配，区分大小写。

## 角色授权的作用域 {#role-grant-scope}

当以下五项全部满足时，角色绑定对请求生效：

1. 主体在请求空间中持有该角色（[空间](#spaces)）。
2. 绑定的 `app` 为 `*` 或等于请求的应用。
3. 绑定的 `space` 为 `*` 或等于请求的空间（`""` 为默认空间）。
4. 绑定未指定 `tenant`，或等于主体的租户。
5. 绑定未过期（`expiresAt`）。

| 绑定的 `space` | 生效范围 |
|---|---|
| `""` | 仅默认空间 |
| `"team-a"` | 仅空间 `team-a` |
| `"*"` | 主体持有该角色的每个空间 |

`*` 只放宽绑定的适用范围，从不改变哪些角色计数：默认空间持有的角色不会在 `team-a` 中生效，即使绑定写了 `space: "*"`。由于应用文档只为自身应用读取，其中的 `app: "*"` 与应用自身 id 效果等价。

## 空间 {#spaces}

请求的空间取自 `CoSec-Space-Id` 参数；未提供时为默认空间 `""`。主体的角色来自令牌的 `roles` 声明（或 `MembershipProvider`）：`viewer` 表示默认空间中的角色，`clerk@team-a` 表示空间 `team-a` 中的角色（[认证](../integration/authentication.md)）。

| 令牌 `roles` | 请求空间 | 计数的角色 |
|---|---|---|
| `["viewer", "clerk@team-a"]` | 默认 | `viewer` |
| `["viewer", "clerk@team-a"]` | `team-a` | `clerk` |
| `["viewer", "clerk@team-a"]` | `team-b` | 无：请求被拒绝 |

若请求声明的空间中主体未持有任何角色，请求将以 `403`（`scope-rejected`）拒绝，绝不会回退到默认空间求值；匿名请求声明空间时返回 `401`。`*` 永远不能作为空间 id。客户端传入空间为何安全，见[信任边界](../guide/security-model.md#trust-boundaries)。

## 租户的角色绑定 {#tenant-role-bindings}

租户可以在自身租户文档中为角色授权，无需修改应用文档：

```json
{
  "schema": 2,
  "revision": 4,
  "publishedAt": "2026-11-01T08:00:00Z",
  "bindings": [
    {
      "id": "auditor-reads-orders",
      "subject": { "role": "auditor" },
      "app": "order",
      "space": "",
      "policy": "perm:order/read"
    }
  ]
}
```

- 不带 `tenant` 的角色授予对象表示本租户中的该角色；指定其他租户无法编译。
- `policy` 可以是本租户策略、平台策略或某个应用的权限策略。绑定应用的权限策略时，`app` 必须恰好等于该应用（否则编译失败），求值时会从该应用文档解析对应策略。
- 租户文档也可将应用的权限策略绑定给 `Anyone` 或本租户的某个主体，同样必须限定到该应用。此时该应用中的请求无论主体持有何种角色都会读取该应用文档，从而使绑定中的 DENY/ALLOW 以及应用文档的[限流规则](./rate-limiting.md)一并生效。
- 租户角色绑定遵循相同的[作用域规则](#role-grant-scope)。

## 选择写法 {#choosing-a-form}

权限和角色各自提供简写和显式两种形式，同一文档可以混用。除非需要显式形式独有的能力，否则优先使用简写：

| 目标 | 优先写法 | 何时改用显式写法 |
|---|---|---|
| 允许某个资源上某个动作的权限 | [简写目录条目](#short-form-permissions)（`action`，可选 `resource`） | 需要条件、DENY 或多条语句时：编写[权限策略](#permission-policies)。同一权限不能同时使用两种写法。 |
| 一组命名的角色权限 | [`roles`](#roles) 条目（应用文档写系统角色；租户文档写自定义角色） | 需要 `Anyone`、主体授予对象、`expiresAt`、break-glass，或一条策略绑定多个角色时：编写[绑定](#granting-permissions-to-roles)。 |
| 在所有空间生效的权限 | 目录分组设 `"spaced": true`（简写）；手写策略 + `"space": "*"` 绑定 | |
| 仅在默认空间生效的权限 | 非 `spaced` 分组（简写）；手写 `"space": ""` 绑定 | |

非 `spaced` 分组中的简写权限会自动附带条件 `{ "eq": ["scope.space", ""] }`。`roles` 条目派生出的绑定使用角色自身的 `space`（租户文档中指定时），未指定时为 `"*"`。

## 简写权限 {#short-form-permissions}

带 `action` 的目录条目用一行定义 `perm:<appId>/<id>`：一条不可附加的 ALLOW 语句，动作和可选 `resource` 取自条目本身。

```json
{
  "catalog": {
    "groups": [
      {
        "name": "仓库",
        "permissions": [{ "id": "warehouse.read", "name": "查看仓库", "action": "wms:warehouse.read" }]
      },
      {
        "name": "入库",
        "spaced": true,
        "permissions": [
          { "id": "inbound.ship", "name": "发货", "action": "wms:inbound.ship", "resource": "inbound/{id}" }
        ]
      }
    ]
  }
}
```

非 `spaced` 分组中的权限仅在默认空间生效（通过 `{ "eq": ["scope.space", ""] }`）；`spaced` 分组中的权限在持有它的角色生效的所有空间（含默认空间）都生效。

- **单一定义**：同一权限 id 不能既在目录中写 `action` 又手写同名策略，否则编译失败。`spaced` 不影响手写策略，手写策略的空间限制需自行编写。
- **可解析的动作**：使用[路由映射](./language.md#route-maps)、OpenAPI 生成器或代码检查产生的动作（也可直接写 HTTP，例如 `"action": "http:GET"`、`"resource": "http:path:/orders/**"`）。
- **纯展示条目**：既无 `action` 也无对应策略的条目仅用于展示，不能被角色引用。

## 角色 {#roles}

角色条目包含 `id`、可选展示字段以及所持权限列表（可为空）。主体像普通角色一样通过令牌 `roles` 声明或 `MembershipProvider` 持有它。

应用文档定义**系统角色**：

```json
{
  "roles": [
    { "id": "wms.clerk", "name": "仓库员", "description": "处理仓库作业", "permissions": ["warehouse.read"] },
    { "id": "wms.admin", "name": "管理员", "permissions": "*" },
    { "id": "wms.draft", "name": "待配置", "permissions": [] }
  ]
}
```

租户文档定义**自定义角色**，每个角色归属单个应用：

```json
{
  "roles": [
    { "id": "night-shift", "app": "wms", "name": "夜班", "permissions": ["warehouse.read"] },
    { "id": "wh-01-keeper", "app": "wms", "space": "wh-01", "name": "一号仓管理员", "permissions": ["inbound.ship"] }
  ]
}
```

| 字段 | 文档 | 含义 |
|---|---|---|
| `id` | 两种，必填 | 文档内唯一。不能为 `*`，也不能含 `@`（成员关系中用于分隔角色与空间）。建议使用不透明 id。 |
| `app` | 租户，必填 | 角色所属的应用；角色只在该应用内授权。 |
| `space` | 租户，可选 | 省略：成员持有该角色的任意空间。指定：仅该空间（`""` 表示默认空间）；不能使用保留 id。 |
| `name`、`description` | 两种，可选 | 展示元数据。 |
| `permissions` | 两种，必填 | 目录权限 id 数组（可为空）。`"*"`（目录定义的全部权限）仅允许用于应用文档。 |

关键规则与告警：

- **系统角色**适用于所有租户，在成员持有该角色的任意空间生效（空间归租户所有，因此系统角色不声明 `space`）。
- **`"*"` 随目录同步更新**：后续新增的权限会自动进入该角色，并在变更差异和审批中体现为新增绑定。租户角色禁止使用 `"*"`，防止应用发布在不知情的情况下扩大租户角色权限。
- **权限缺失**：应用文档引用未定义权限会编译失败。租户文档独立编译，因此控制面报 `REFERENCES` 发现；数据面上缺失权限会导致求值结果为 `Indeterminate`（失败即拒绝）。
- **空间与重名告警**：带非空 `space` 的租户角色若引用了非 `spaced` 分组的简写权限，会触发告警（该权限在此空间永远无法匹配）。租户角色与所属应用的系统角色重名也会触发告警（持有该角色的成员获得两者并集）。
- **跨应用系统角色 id**：成员关系只记录 `role@space` 而不含应用。使用 `MembershipProvider` 或未绑定应用的令牌时，持有某角色会在所有定义了该 id 的应用中生效（绑定单应用的令牌仅在该应用生效）。若应用文档定义了另一应用已使用的系统角色 id，控制面会发出告警并列出冲突应用；除非有意跨应用共享，建议以应用为前缀命名（如 `wms.clerk`）。
- **不支持 `expiresAt`、break-glass、主体或 `Anyone`**：这些场景请使用[绑定](#granting-permissions-to-roles)。同一角色 id 的角色条目与显式绑定取并集。

角色以紧凑形式存储，但所有读取授权语义的环节都会先展开为派生绑定（`role:<roleId>@<app>:<permission>`，排在手写绑定之后）：编译、授出分析、引用索引、差异、`simulate`、`explain` 与 `analyze` 都作用于展开结果。派生绑定与手写绑定共同计入 [`maxRoleBindings`](./language.md#entry-budgets) 预算（默认 20,000），简写目录权限计入 `maxPolicies` 与 `maxStatements`；超出控制面预算的变更将停留在草稿。除控制面预算外，单份文档的角色最多派生 **50,000** 条绑定（超出将在 `$.roles` 处编译失败）。

### 授权者需要什么 {#what-a-grantor-needs}

`putRole` 需要对 `doc/tenant/<t>/role/<id>` 拥有 `cosec:write`。若新增了派生绑定，还需对相应作用域拥有 `cosec:grant`；`removeRole` 和只缩减权限的 `putRole` 仅需 `cosec:write`。同理，让 `"*"` 角色派生出新绑定的 `putCatalog` 或 `putPolicy` 也需要对应的 `cosec:grant`。因此管理员权限可以收窄到比 `cosec:tenant-admin` 更细的粒度：

| 管理员 | `cosec:write` | `cosec:grant` |
|---|---|---|
| 权限配置员 | `doc/tenant/<t>/role/*` | `scope/<t>/*/*` |
| 空间管理员 | `doc/tenant/<t>/role/*` | `scope/<t>/wms/wh-01` |

[授出分析](./testing.md#approval)按单个权限拆分角色，`NOT_COVERED` 会指出未能证明的那一项：

| 角色授予的权限 | 有效作用域 | 授权者需持有该权限的范围 |
|---|---|---|
| 非 `spaced` 权限 | 默认空间 | 默认空间 |
| 指定 `space: S` 的角色上的任意权限 | `S` | `S` |
| 未指定 `space` 的角色上的 `spaced` 权限 | 所有空间 | 所有空间（经附加策略或 `space: "*"` 的主体绑定） |

通过角色持有的权限仅在持有该角色的空间计数，无法覆盖“所有空间”，因此第三行结果为 `UNKNOWN` 并进入审批流程。

租户所有者最适合用附加策略建模：令牌 `policies` 声明一条可附加策略，授出分析会将其计为覆盖所有应用和空间。所有权归属留在身份系统中管理，无需修改策略文档。

## 从外部事实源同步角色 {#syncing-roles-from-an-external-source}

当外部系统（例如事件溯源身份服务）负责管理角色和权限时，可将 CoSec 文档作为下游投影，但仍**必须只通过控制面写入**（直接写 Redis 会绕过校验、编译和审计）。

| 外部源变更 | 控制面操作 |
|---|---|
| 角色权限更新 | 不带 `ifMatch` 的 `putRole` |
| 角色删除 | `removeRole` |
| 应用权限更新 | `putCatalog` |
| 定期对账 | 外部源为唯一写入方时使用 `apply` 的 `REPLACE`（`MERGE` 只增改不删除；未列出的条目会保留并产生 `WARNING`） |

- 每次变更执行 `propose`、`skip-shadow`、`publish`（`ControlClient.proposeAndPublishWithoutShadow`）。同步租户角色时，使用持有[角色类](./testing.md#the-role-class)的服务主体（对租户文档拥有 `cosec:manage-roles`、`cosec:write`、`cosec:skip-shadow`，并对相应作用域拥有 `cosec:grant`）。它发起的纯角色变更无需人工审批，并在变更记录中记下所用类别。控制面自身应用（`cosec.control.app-id`）的角色不在该类范围内（增删始终需人工审批），其他变更（如应用目录）也走常规授出分析与人工审批：通过 `ControlService` 或服务端口时，无论调用方声明谁，都不具备信任根身份（[测试策略](./testing.md#approval)）。
- `putRole` 整体替换角色，重放天然幂等；遇到 `409` 冲突由投影重试即可。
- `skip-shadow` 会占用文档的暂存槽，与正在进行的影子窗口互斥：避免人工编辑与自动同步同时修改同一份文档。

## 存储目录和授权 {#storing-catalogs-and-grants}

应用文档归平台所有：仅 `(platform)` 主体可修改，租户主体只能修改自身租户文档。通过控制面可以整份发布（`POST /documents/app:order:apply`）或逐条修改（`putCatalog`、`putPolicy`、`putBinding`、`putRole`）；首个修订也可用 `cosec-migrate publish` 写入。详见[测试策略](./testing.md)与[存储](../operations/storage.md)。

## 从 OpenAPI 生成目录 {#generating-a-catalog-from-openapi}

引入 `cosec-openapi` 和 springdoc 后，`cosecServiceGenerator` actuator 端点会从 springdoc 扫描到的 OpenAPI 文档生成两份产物：

- `cosecServiceGenerator/routes` —— [路由映射](./language.md#route-maps)。
- `cosecServiceGenerator/app` —— 应用文档。

映射规则：

- **服务名**：优先取 `info.x-cosec-service`，否则取 `info.title`。
- **动作**：优先取 `x-cosec-action`，否则为 `<service>:<operationId>`。（生成 `app` 时，所有动作的服务前缀必须与 `<service>` 一致。）
- **资源**：优先取 `x-cosec-resource`，否则按顺序取路径中的所有变量拼成 `<service>/{<var>}/...`（例如 `/users/{id}/avatar/{size}` 生成 `user/{id}/{size}`；无变量时为 `<service>`）。
- **路由路径**：将操作的 `servers` 路径（依次回退到 Path Item、文档级 `servers`）拼在操作路径前，并去掉 Spring 上下文路径（`server.servlet.context-path`、`spring.webflux.base-path`），与 CoSec 实际授权路径保持一致（例如服务器 `https://api.example.com/api/v1` 加 `/orders/{id}` 得到 `/api/v1/orders/{id}`）。springdoc 自动写入的 `Generated server url`（缓存自最近一次 API 文档请求）会被忽略；未显式声明服务器时，路由位于应用根路径。
- **目录**：按操作的第一个标签分组（无标签为 `default`），每个动作生成一条[简写权限](#short-form-permissions) `<verb>`，允许该动作作用于任意资源（即策略 `perm:<service>/<verb>`）。分组默认非 `spaced`（仅默认空间生效）；使用空间的应用需手动加上 `"spaced": true`（[使用空间的应用](../scenarios/spaces.md)）。不会自动生成角色和绑定，请按需补充、评审后发布。

遇到以下情况时生成直接失败而非猜测：

- springdoc 未提供单一 OpenAPI 文档或未扫描到任何操作；
- 操作同时缺少 `operationId` 与 `x-cosec-action`、`operationId` 重复，或两个操作可能匹配同一请求；
- 多个服务器路径不一致，或服务器路径包含变量、相对路径或点段（`.`/`..`）；
- OpenAPI 3.1 的 Path Item `$ref` 未指向同文档 `#/components/pathItems/<name>`、目标不存在、形成环，或在 `$ref` 旁同时定义了操作。

完整可运行示例：[系统角色与自定义角色](../scenarios/roles.md)、[使用空间的应用](../scenarios/spaces.md)、[租户所有者](../scenarios/tenant-owner.md)和[从外部事实源同步角色](../scenarios/external-source.md)。

**下一步：** 限制被允许的请求能以多高的频率执行，见[限流](./rate-limiting.md)。
