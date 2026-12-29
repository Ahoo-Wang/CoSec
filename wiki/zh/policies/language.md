---
title: "策略语言"
description: "CoSec 文档每个字段的含义：平台、应用和租户文档，策略、语句、动作、资源、条件、绑定、目录和限流规则。"
---

# 策略语言 {#policy-language}

CoSec 文档格式（`schema: 2`）的字段参考。决策语义与安全保证见[安全模型](../guide/security-model.md)；安全变更与发布流程见[测试策略](./testing.md)。

所有文档按严格模式解码并整体编译：未知字段、重复键、错误 JSON 类型、无效模式或条件、悬空本地引用都会导致整份文档失败。失败的文档永远不会被安装，依赖它的请求失败即拒绝（除非有 DENY 匹配，否则返回 `503`；见[失败即拒绝](../guide/security-model.md#fail-closed)）。

## 文档 {#documents}

| 文档 | 键 | 范围 | 包含内容 |
|---|---|---|---|
| 平台文档 | `platform` | 部署 | 共享策略、`Anyone`（`*`）与主体绑定、break-glass 绑定、限流规则、`limits`、`attributes`、`boundaries`。 |
| 应用文档 | `app:<appId>` | 应用 | [目录](#catalogs)、权限策略 `perm:<appId>/<permission>`、系统[角色](#roles)、角色绑定、限流规则。 |
| 租户文档 | `tenant:<tenantId>` | 租户 | 租户策略、绑定（`Anyone`、主体、角色）、自定义[角色](#roles)、`boundary`、限流规则。 |

每个请求都会读取 `platform` 和所属租户文档（匿名请求为租户 `(0)`）。仅当主体在请求空间中至少持有一个角色，或租户文档将该应用的某个权限策略绑定给了 `Anyone` 或某个主体时，才读取 `app:<appId>`；被黑名单拦截的请求只读取 `platform`。未发布的应用或租户文档视为空文档；缺失 `platform` 文档会导致所有请求返回 `503`。

租户 id 和应用 id 均为单个路径段：非空白、不能为 `*`、至多 128 个字符，且不含 `:`、`/`、控制字符或落单 UTF-16 代理项（控制面资源形如 `doc/tenant/<tenantId>/…` 与 `scope/<tenantId>/<appId>/<space>`）。其余字符均为普通字符（如 `acme.west`、`acme-west`、`acme west`）。租户或应用违反此规则的令牌会被拒为 `token-invalid`（[升级](../operations/upgrading.md#tenant-and-app-ids-hold-no-slash)）。

租户文档示例：

```json
{
  "schema": 2,
  "revision": 3,
  "publishedAt": "2026-11-01T08:00:00Z",
  "policies": [
    {
      "id": "order-reader",
      "statements": [
        {
          "name": "read-orders",
          "effect": "allow",
          "action": "order:read",
          "resource": "order/**"
        }
      ]
    }
  ],
  "bindings": [
    {
      "id": "support-reads-orders",
      "subject": { "role": "support" },
      "app": "order",
      "space": "",
      "policy": "order-reader"
    }
  ]
}
```

### 文档头 {#header}

| 字段 | 类型 | 必填 | 含义 |
|---|---|---|---|
| `schema` | 整数 | 是 | 格式版本，必须为 `2`。 |
| `revision` | 整数 | 是 | 正整数，每次发布递增。 |
| `publishedAt` | 字符串 | 是 | 带 `Z` 或偏移量的 ISO-8601 时刻（如 `2026-11-01T08:00:00Z`）。 |
| `provenance` | 对象 | 否 | 发布元数据（[来源记录](#provenance)），由控制面和 `cosec-migrate` 写入。 |

提交整份文档（`:apply`）时必须带合法文档头；发布时控制面会覆写 `revision`、`publishedAt` 和 `provenance`。

### 各文档的字段 {#sections-by-document}

| 字段 | 平台 | 应用 | 租户 |
|---|---|---|---|
| `policies`、`bindings`、`rateLimits` | 是 | 是 | 是 |
| `catalog` | | 是 | |
| `roles` | | 是 | 是 |
| `limits`、`attributes` | 是 | | |
| `boundaries` | 是 | | |
| `boundary` | | | 是 |

出现文档种类不支持的字段时，解码失败。

## 策略 {#policies}

策略是命名的语句列表，仅在被[绑定](#bindings)或[附加策略](#attachments)引用时生效。

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `id` | 字符串 | 必填 | 文档内唯一。 |
| `attachable` | 布尔 | `false` | 主体是否可[附加](#attachments)该策略。 |
| `boundary` | 布尔 | `false` | 标记为平台[边界](#boundaries)策略。 |
| `condition` | 条件 | 无 | 守护策略内所有语句。不能读取[路径变量](#path-variables)。每个请求至多求值一次，且仅在某条语句匹配动作和资源后求值。 |
| `statements` | 数组 | 必填 | [语句](#statements)列表。 |

策略 id 规则：

- `perm:<appId>/<permission>` —— 应用权限策略，只能在 `app:<appId>` 中定义，不可附加（[角色权限](./role-permissions.md)）。
- `cosec:blacklist`、`cosec:root`、`cosec:platform-admin`、`cosec:tenant-admin`、`cosec:tenant-viewer` —— 内置策略，任何文档均不得定义。控制面同时拒绝以 `cosec:`、`g:`、`r:` 或 `role:` 开头的新 id。
- 租户策略不得复用平台策略 id（控制面直接拒绝）。数据面上，引用冲突 id 的绑定或附加策略会导致 Indeterminate（`503`），除非有 DENY 匹配或两者内容完全一致（此时执行平台策略）。

## 语句 {#statements}

当任一动作模式匹配、任一资源模式匹配、语句 `condition` 成立且所属策略 `condition` 成立时，语句匹配。

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `name` | 字符串 | `""` | 出现在决策、追踪与 `explain` 中。 |
| `effect` | `"allow"` 或 `"deny"` | 必填 | 语句效果。 |
| `action` | [动作模式](#actions)或其非空数组 | 必填 | `"*"` 匹配所有动作。 |
| `resource` | [资源模式](#resources)、模式对象或其非空数组 | **所有服务的所有资源** | 省略 `resource` 即匹配任意资源——例如在 `platform` 中把 ALLOW `{"action": "http:GET"}` 绑定给 `"*"`，会向所有租户（含匿名调用方）放行所有服务的全部 `GET`（[场景](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/no-resource)）。ALLOW 语句务必写明 `resource`。 |
| `condition` | [条件](#conditions) | 恒为真 | 守护条件。 |
| `onMissing` | `"indeterminate"` 或 `"nomatch"` | `"indeterminate"` | 外部属性不可用时的行为（[外部属性](#external-attributes-and-onmissing)）。仅适用于读取外部属性的条件。 |
| `onMissingConfirmed` | 对象 | 无 | `onMissing: "nomatch"` DENY 的确认记录：`{"by": {"tenant", "principal"}, "change"}`。仅由控制面写入。 |

DENY 不允许写裸资源类型（如 `order`，仅匹配空 id）；请写 `order/**`。裸资源类型 DENY 编译失败。

## 动作 {#actions}

| 模式 | 匹配 |
|---|---|
| `service:verb` | 精确动作。 |
| `service:*` | `service` 的所有动词。 |
| `*` | 所有动作。 |

不支持其他通配符。匹配区分大小写（`http:get` ≠ `http:GET`）。两部分均不能为空，且不含 `:`、空白或控制字符；名称中的[保留字符](#reserved-characters)及 `*`、`?`、`{`、`}` 必须转义（如方法 `M!` 写作 `http:M\!`）。

动作来源：

- **已映射的 HTTP 请求**（[路由映射](#route-maps)）：使用路由的 `service:verb` 动作与类型化资源（`HEAD` 优先走 `HEAD` 路由，否则回退到 `GET` 路由）。`http:*` 语句永不匹配已映射请求。
- **未映射的 HTTP 请求**：动作为 `http:<METHOD>`，资源类型为 `http`、id 为规范化后的路径。`HEAD` 按 `http:GET` 求值，含小写字母的方法在求值前即返回 `400`；因此 `http:HEAD` 与含小写字母的 `http` 动词（如 `http:get`）编译失败。`service:verb` 语句永不匹配未映射请求。
- **代码检查**：调用方直接传入动作与资源（[代码中的检查](../integration/checks.md)）。

**拼写提醒**：编译只检查语法，不校验是否存在产出该动作或资源类型的路由映射（仅拒绝 `http:HEAD` 和小写 `http` 动词）。请用[测试场景](./testing.md#prove-it-with-a-test)或 [`simulate`](./testing.md#simulating-a-request) 验证 DENY 规则。

### 路由映射 {#route-maps}

从 `cosec.authorization.routes.location` 加载（`cosec-routes.json`；见[配置](../operations/configuration.md)），将 HTTP 路由映射为业务动作和类型化资源：

```json
{
  "service": "order",
  "routes": [
    { "method": "GET", "path": "/orders/{orderId}", "action": "order:read", "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- `path` 为 [HTTP 路径模式](#http-paths)；`resource` 为由字面量与 `path` 变量组成的类型化资源。
- 路由映射原子加载：空映射、非法路由、或同方法下可能匹配同一请求的两条路由都会导致启动失败。
- 捕获值含 `/`（解码后的 `%2F`）的请求直接返回 `400`。
- 网关不加载路由映射（请求保持在 `http` 命名空间）。
- 可通过 `cosecServiceGenerator/routes` 从 OpenAPI 生成（[角色权限](./role-permissions.md#generating-a-catalog-from-openapi)）。

## 资源 {#resources}

资源由类型与 id 组成：`order/42` 为 `(order, 42)`；HTTP 路径为 `(http, /orders/42)`。

### 类型化资源 {#typed-resources}

语法：`type` 或 `type/segment/...`。

| 片段 | 匹配 |
|---|---|
| 字面量 | 精确文本，区分大小写 |
| `*` | 单个非空片段 |
| `{name}` | 单个非空片段，捕获为[路径变量](#path-variables) |
| `**`（仅末尾） | 零个或多个后续片段 |

| 模式 | `order`（空 id） | `order/42` | `order/42/items` |
|---|---|---|---|
| `order` | 是 | | |
| `order/*` | | 是 | |
| `order/{orderId}` | | 是 | |
| `order/**` | 是 | 是 | 是 |
| `order/*/items` | | | 是 |

id 按 `/` 切分并原样比较（不解码、不裁剪）。`type` 不能为 `http` 或含 `:`。字面量不含空白或控制字符；`*`、`?`、`{`、`}` 及[保留字符](#reserved-characters)需转义（如 `file/a\(1\).txt`）。

### HTTP 路径 {#http-paths}

`http:path:<pattern>` 匹配经管道规范化后的 `http` 资源（[Web 集成](../integration/web.md)）。非末尾空段、编码 `/` 与 `\` 在匹配前即被管道以 `400` 拒绝。

末尾 `/` 行为：
- **ALLOW 与边界**：末尾 `/` 参与匹配（`/admin` 不匹配 `/admin/`；`/admin/**` 两者皆匹配）。
- **DENY 与限流规则**：路径和模式末尾的单个 `/` 均忽略（`/orders/{id}` 同时匹配 `/orders/123/` 并捕获 `123`；`/orders/` 同时匹配 `/orders`；根路径 `/` 保留）。

支持的 Spring `PathPattern` 子集：

| 元素 | 匹配 |
|---|---|
| 字面量片段 | 精确片段 |
| `?` | 单个字符 |
| 片段内 `*` | 零个或多个字符（如 `/files/*.pdf`） |
| 整段 `*` | 单个片段 |
| `{name}` | 单个片段并捕获 |
| `**` 或 `{*name}` | 零个或多个片段（`{*name}` 捕获剩余路径）；仅允许在首尾且每个模式至多一个（`/admin/**` 也匹配 `/admin`）。 |

编译期拒绝：`{name:regex}`、空模式、除独立 `*` 外可匹配空串的片段（如 `{a}{b}`、`*{a}`）、`{}` 或 `{*}`、落单 UTF-16 代理项、未转义的[保留字符](#reserved-characters)，以及不可能匹配任何规范化路径的模式（含 `\`、`;`、控制字符、`.`/`..` 片段，或长度超过 256 字符的片段）。

模式对象（仅限 `http:path:`）：

```json
{ "pattern": "http:path:/Reports/{id}", "caseSensitive": false, "decodeAndParseSegments": true }
```

| 选项 | 默认值 | 含义 |
|---|---|---|
| `caseSensitive` | `true` | `false` 时字面量忽略 ASCII 大小写。DENY 亦可用（后端大小写不敏感路由时建议设为 `false`）。 |
| `decodeAndParseSegments` | `true` | `true` 按百分号解码并去除 `;` 路径参数后匹配；`false` 按原始片段匹配（`%2F` 仍视作 `/`，且原始长度超过 256 字符的片段永不匹配）。**仅允许用于 ALLOW**：DENY 和限流规则设为 `false` 会编译失败，防止百分号编码（如 `/%61dmin/users`）绕过规则。 |

### 路径模式的上界 {#path-pattern-bounds}

固定的编译期上界，用于限制单请求模式匹配开销：

| 上界 | 限制 |
|---|---|
| `http:path:` 模式长度 | `http:path:` 后 ≤ 2,048 字符（转义计 1 字符） |
| 类型化资源模式长度 | ≤ 2,058 字符（转义计 1 字符） |
| 混合通配片段（`*`、`?` 或 `{name}` 与文本混排，如 `report-*.pdf`） | ≤ 16 个部分（每个通配符/捕获及连续文本各算 1 部分；连续 `*` 合并：`a**b` → `a*b`） |
| 单文档总通配单位（策略、边界、限流规则合计） | ≤ 2,048 单位（每个混合片段计 `部分数 + 字面量字符数`，如 `report-*.pdf` = 3 + 11 = 14）。前导 `**`/`{*name}` 后的片段以及按捕获变量分桶的限流规则计两次。 |

纯字面量、整段 `*`/`{name}`、`**` 和 `{*name}` 计 0 单位。超出上界的已存储文档安装失败并失败即拒绝。每个策略每遍在每份绑定文档中至多求值一次（外加附加策略一次），使最坏匹配耗时受控（256 字符片段在满预算下约 0.5 ms/请求）。

### 保留字符 {#reserved-characters}

`[ ] ( ) | ! ^ $ \` 在所有模式（HTTP 路径、类型化资源、动作、路由路径及路由资源字面量）中均为保留字符；未转义直接编译失败并指出字符与位置。

使用 `\` 转义 `[ ] ( ) | ! ^ $ \ * ? { }` 中任意字符；其余转义编译失败。转义后的 `*`、`?`、`{`、`}` 按字面匹配（动作服务名/动词内必须转义）。

| 期望匹配 | 模式写法 | JSON 字符串 |
|---|---|---|
| `/odata/$metadata` | `http:path:/odata/\$metadata` | `"http:path:/odata/\\$metadata"` |
| `/files/a(1).txt` | `http:path:/files/a\(1\).txt` | `"http:path:/files/a\\(1\\).txt"` |
| `/Products(42)` 并捕获 `42` | `http:path:/Products\({id}\)` | `"http:path:/Products\\({id}\\)"` |
| 字面量 `*` 片段 | `http:path:/files/\*` | `"http:path:/files/\\*"` |
| HTTP 方法 `M!` | `http:M\!` | `"http:M\\!"` |

转义字符匹配解码后的对应字符（`\(` 同时匹配 `(` 与 `%28`）。HTTP 路径模式不能转义 `\`（请求路径不含 `\`）；类型化资源与动作可以。`cosec-migrate` 会转义 7.x 模式中的保留字符，`cosec-openapi` 会转义 OpenAPI 模板外的字面量。

## 路径变量 {#path-variables}

`{name}`（类型化或 HTTP）与 `{*name}`（HTTP）捕获的变量仅能被该语句的 `condition` 或限流规则的 `key` 以 `resource.var.<name>` 读取：

```json
{
  "name": "own-profile",
  "effect": "allow",
  "action": "http:*",
  "resource": "http:path:/users/{userId}/**",
  "condition": { "eq": ["resource.var.userId", { "attr": "subject.id" }] }
}
```

- **全模式捕获**：语句读取的每个 `resource.var.<name>` 都必须被该语句的每一个资源模式捕获，否则编译失败。策略级 `condition` 不能读取路径变量。
- **多资源模式**：语义等价于每个模式写一条语句。按书写顺序依次用各匹配模式的捕获值求值条件，任一成立即命中；均不成立且任一求值出错则语句出错（DENY → Indeterminate，ALLOW → 未命中），因此模式顺序永不改变决策。
- **限流 `key`**：取书写顺序中第一个使规则条件成立的模式的捕获值。
- **命名与值**：Java 标识符加 `-`，同一模式内每个变量名至多捕获一次。捕获值为解码后的片段值（`{*name}` 为剩余路径），仅用于值比较，永不作为模式解析。

## 条件 {#conditions}

仅包含一个运算符的 JSON 对象（`ignoreCase` 可与 `eq`、`prefix` 并列）。所有属性路径和操作数类型在编译期校验。

```json
{ "and": [
  { "eq": ["subject.authenticated", true] },
  { "in": ["scope.space", ["team-a", "team-b"]] },
  { "not": { "cidr": ["environment.ip", ["10.0.0.0/8"]] } },
  { "eq": ["resource.var.ownerId", { "attr": "subject.id" }] }
] }
```

### 运算符 {#operators}

| 运算符 | 形式 | 为真条件 | 属性类型 |
|---|---|---|---|
| `eq` | `[attribute, literal]` | 值等于字面量。`"ignoreCase": true`（仅 String）折叠 ASCII 大小写（[大小写折叠](#case-folding)）。 | String、Bool、Ip |
| `eq` | `[attribute, {"attr": attribute}]` | 两个值均存在且相等（类型相同）。 | String、Bool、Ip |
| `in` | `[attribute, [literals]]` | 值在列表中（1..`maxInValues`）。 | String、Bool、Ip |
| `in` | `[literal, attribute]` | 集合包含该字符串字面量。 | Set |
| `prefix` | `[attribute, "text"]` | 值以该文本开头（String 支持 `ignoreCase`）。`Labels` 按完整标签匹配（`com.example` 匹配 `example.com` 与 `api.example.com`，不匹配 `badexample.com`）。 | String、Labels |
| `cidr` | `[attribute, ["block", ...]]` | IP 落在任一 IPv4/IPv6 CIDR 网段内（1..`maxCidrBlocks`）。 | Ip |
| `time` | `{...}` | 请求时间落在窗口内（[时间条件](#time-conditions)）。 | |
| `exists` | `"attribute"` | 属性存在（`Labels` 检查其主机是否存在）。 | 任意 |
| `and` | `[conditions]` | 全部为真（≥ 1，自左向右遇假短路）。 | |
| `or` | `[conditions]` | 任一为真（≥ 1，自左向右遇真短路）。 | |
| `not` | `condition` | 操作数为假。 | |

字面量仅限 JSON 字符串或布尔值（不支持数字；字符串不隐式转布尔）。无 `true`/`false` 常量条件，不需要条件时直接省略 `condition`。

### 大小写折叠 {#case-folding}

`ignoreCase` 仅折叠 ASCII `A`–`Z`（`Ärzte` 不匹配 `ärzte`，U+212A `K` 与 U+017F `ſ` 不匹配 ASCII `k`/`s`）。当漏掉拼写可能放宽访问时，含非 ASCII 字母的 `ignoreCase` 编译失败：

- 偶数层 `not` 下的 DENY 条件（0、2、…）；
- 奇数层 `not` 下的 ALLOW 条件；
- 限流规则条件（与 DENY 极性相同）；
- 策略条件（按其守护的每条语句的极性判定）。

请用不带 `ignoreCase` 的 `in`（或 `or` 组合 `prefix`）显式列出全部拼写。在收窄访问的方向（如正向 ALLOW），允许编译且控制面校验发出警告。纯 ASCII 字面量在任何位置都允许使用 `ignoreCase`。

### 属性 {#attributes}

| 属性 | 类型 | 值 |
|---|---|---|
| `subject.id` | String | 主体 id；匿名主体时缺失。不得与 `(` 开头的字面量比较（区分匿名与已认证请用 `subject.authenticated`）。 |
| `subject.tenant` | String | 请求租户（匿名时为 `(0)`）。 |
| `subject.authenticated` | Bool | 凭证是否被接受。 |
| `subject.roles` | Set | 主体在所有空间的裸角色 id 集合。 |
| `subject.scopedRoles` | Set | 声明形式的角色集合：默认空间为 `role`，其他空间为 `role@space`。 |
| `subject.attributes.<name>` | String | 令牌 `attributes` 条目文本值（[认证](../integration/authentication.md)）。 |
| `scope.tenant` | String | 同 `subject.tenant`。 |
| `scope.app` | String | 请求应用；无应用时缺失。 |
| `scope.space` | String | 请求空间（默认空间为 `""`）。 |
| `scope.roles` | Set | 主体在请求空间中的角色集合。 |
| `action.service`、`action.verb` | String | 动作的服务名与动词。 |
| `resource.type`、`resource.id` | String | 资源的类型与 id。 |
| `resource.attributes.<name>` | String | **编译失败**：没有任何路径填充资源属性；请将事实编入资源 id 并读取 `resource.var.<name>`（[对象级规则](../integration/checks.md#object-level-rules)）。 |
| `resource.var.<name>` | String | 捕获的[路径变量](#path-variables)。 |
| `environment.ip` | Ip | 客户端 IP（[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)）。未上报时缺失；若宿主上报非 IP 文本（如 `unknown`），按 `onMissing: indeterminate` 外部属性不可用处理（DENY → `503`）。 |
| `environment.time` | Instant | 请求时间；仅 `time` 可读。 |
| `environment.device` | String | `CoSec-Device-Id` 参数；为空时缺失。 |
| `environment.blocked` | Bool | 请求是否命中黑名单。 |
| `http.header.<name>` | String | 请求头 `<name>`；未发送时缺失（[请求头](#headers)）。 |
| `http.origin`、`http.referer` | String | `Origin` 与 `Referer` 请求头。 |
| `http.origin.host`、`http.referer.host` | String | `Origin`/`Referer` URL 的小写主机名，去除末尾点号（`evil.com.` → `evil.com`）；非带主机 URL 时缺失。 |
| `http.origin.host.labels`、`http.referer.host.labels` | Labels | 倒序小写主机标签（`api.example.com` → `com.example.api`），供 `prefix` 使用。 |
| `request.attributes.<name>` | String | 宿主提供的非 HTTP 请求属性。网关设置 `request.attributes.cosec.audit.routeId`（路由 id）与 `request.attributes.cosec.identity.forward`（转发身份路由如 `lb://` 或元数据 `cosec-identity: true` 为 `true`，其余为 `false`）。WebFlux 和 WebMvc 不设置任何值。 |
| `ext.<provider>.<name>` | 声明类型 | [外部属性](#external-attributes-and-onmissing)。 |

表外路径一律编译失败。

### 请求头 {#headers}

请求头名必须是 ASCII `token`（RFC 9110：字母、数字与 ``!#$%&'*+-.^_`|~``），仅折叠 ASCII 大小写（`http.header.X-Team` = `http.header.x-team`）。

**禁止读取凭证请求头**：条件和限流 `key` 均不得读取 `authorization`、`proxy-authorization`、`cookie`、`set-cookie`、`x-api-key`、`cosec-identity`（[`ConditionChecker.CREDENTIAL_HEADERS`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/model/src/main/kotlin/me/ahoo/cosec/model/condition/ConditionChecker.kt)）以及 `cosec.pipeline.api-key-header` 指定的自定义头（不区分大小写）。引用它们的文档编译失败。

**重复请求头**：多份值相同时取该值；多份值不同时，只要请求所依据文档中的任意语句、策略条件、边界或限流 `key` 读取了该请求头，管道即在求值前返回 `400`（`invalid-request`），与语句效果及是否命中无关，防止侧信道泄露。

### 匹配角色 {#matching-roles}

角色授权请优先使用[角色绑定](./role-permissions.md)。仅当条件确需判断角色时测试集合：

```json
{ "in": ["auditor", "scope.roles"] }
```

`scope.roles` 仅含请求空间的角色，`subject.roles` 含全部空间的角色，`subject.scopedRoles` 含 `role@space` 字符串。匿名主体角色集合为空。

### 缺失值 {#absent-values}

请求没有对应值时属性缺失（如匿名主体的 `subject.id`、无应用请求的 `scope.app`）。匿名主体 id `(0)` 对文档不可见：将 `subject.id` 与 `(` 开头的字面量比较会编译失败；请使用 `{"eq": ["subject.authenticated", false]}`。

- `eq`、`in`、`prefix`、`cidr`、`time`、`exists` 对缺失值均为 `false`。
- 缺失值不等于任何值（既不等于 `""`，也不等于另一缺失值）。
- `not` 正常取反，因此 `{"not": {"eq": [...]}}` 在属性缺失时为 `true`。

### 时间条件 {#time-conditions}

`time` 求值 `environment.time`。`notBefore`、`notAfter`、`daysOfWeek`、`from`/`to` 至少指定一项。

| 字段 | 含义 |
|---|---|
| `notBefore` | ISO 日期时间；早于此时为假（无偏移时按 `zone` 解释）。 |
| `notAfter` | ISO 日期时间；达到或晚于此时为假。必须晚于 `notBefore`。 |
| `zone` | 时区 id：`UTC`（默认）、偏移量（`+08:00`、`UTC+8`）或地区（`Asia/Shanghai`）。 |
| `daysOfWeek` | 大写 `MON` … `SUN` 非空数组。 |
| `from`、`to` | 时刻（`HH:mm`、`HH:mm:ss` 或 `HH:mm:ss.fff`）；必须成对出现且不等。窗口为 `[from, to)`。`from > to` 时跨午夜，午夜后时段归属起始日。 |

```json
{ "time": { "zone": "Asia/Shanghai", "daysOfWeek": ["MON", "TUE", "WED", "THU", "FRI"], "from": "09:00", "to": "18:00" } }
```

### 外部属性与 onMissing {#external-attributes-and-onmissing}

`ext.<provider>.<name>` 由属性提供者 `AttributeProvider` 提供（[扩展](../architecture/extending.md)），仅在候选语句引用时获取。声明类型：`string`、`bool`、`stringSet`、`ip`。未在任何提供者或平台 [`attributes`](#limits-and-attributes) 中声明的路径编译失败。所有宿主与控制面应保持相同的提供者集合（[影子模式](./testing.md#trying-changes-in-shadow-mode)）。

提供者返回空值时属性*缺失*；提供者失败、超时或未调用时属性*不可用*，由 `onMissing` 决定：

| `onMissing` | DENY | ALLOW |
|---|---|---|
| `indeterminate`（默认） | 除非另有 DENY 匹配，决策为 Indeterminate（`503`）。 | 跳过；若无其他语句允许，决策为 Indeterminate（`503`）。 |
| `nomatch` | 不可用期间 DENY 不匹配。必须带 `onMissingConfirmed`（作者确认后由控制面写入；[变更](./testing.md#changes)）。 | 跳过，在无该语句的情况下继续决策。 |

除经确认的 `nomatch` DENY 外，不可用属性永不会将 Deny 或 Indeterminate 转为 Permit。

### 限制 {#limits}

每个条件的编译期上界，可在平台文档 [`limits`](#limits-and-attributes) 中配置：

| 限制 | 默认值 | 约束 |
|---|---|---|
| `maxNodes` | 64 | 单个条件的节点数。 |
| `maxDepth` | 8 | 单个条件的嵌套深度。 |
| `maxInValues` | 1024 | 单个 `in` 的字面量数，或 `time.daysOfWeek` 条目数。 |
| `maxCidrBlocks` | 256 | 单个 `cidr` 的网段数。 |
| `maxLiteralBytes` | 1024 | 单个字面量或属性路径的 UTF-8 字节数。 |
| `maxCost` | 256 | 节点权重之和：`and`/`or`/`not`/`exists` = 1；`eq`/`prefix` = 2；`in`/`cidr` = 4；`time` = 8。 |

## id 与特殊值 {#ids-and-special-values}

文档中所有 id 不得包含控制字符（`U+0000`–`U+001F`、`U+007F`–`U+009F`）或落单 UTF-16 代理项（涵盖策略 id、语句名、绑定 id/授予对象/应用/空间/策略、边界、角色 id/应用/空间/权限、目录权限 id、外部属性路径、条件/限流属性路径及路径变量名）。违规文档编译失败并以转义形式报告（如 `\u000A`）。展示字段（`name`、`description`）允许任意格式良好的文本（含 emoji 代理对）。

| 类别 | 允许 | 拒绝 |
|---|---|---|
| 租户、应用 | ≤ 128 字符，单个路径段 | 空白、`*`、`:`、`/`、控制字符、落单代理项 |
| 主体 | 非空字符串，租户内唯一 | 令牌或绑定中以 `(` 开头 |
| 空间 | 任意字符串（`""` = 默认空间） | `*`、以 `(` 开头 |
| 角色 | 非空字符串 | `*`、`@` |

| 保留值 | 位置 | 含义 |
|---|---|---|
| `*` | 绑定 `subject`/`app`/`space`；模式 | 通配符（“任意”）；永不作字面 id |
| `(0)`（租户） | 租户文档、安全上下文 | 默认租户（匿名调用方与无租户凭证） |
| `(0)`（主体） | 安全上下文、决策事件 | 匿名主体（文档不可见；见[缺失值](#absent-values)） |
| `(platform)` | 租户 id | 平台租户（系统运维方） |
| `""` | `scope.space`、绑定 `space`、不含 `@` 的角色声明 | 默认空间 |
| `(default)` | 控制面资源名（`scope/<tenant>/<app>/(default)`） | 默认空间的资源名写法；非请求空间 |
| `cosec:…` | 策略 id | [内置策略](../guide/security-model.md#built-in-policies) |

所有以 `(` 开头的 id 均归 CoSec 保留（[概念](../guide/concepts.md#tenant)）。

## 绑定 {#bindings}

绑定表示：*授予对象*在*应用*和*空间*中受*策略*约束。

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `id` | 字符串 | 必填 | 文档内唯一。控制面拒绝以 `cosec:`、`g:`、`r:` 或 `role:` 开头的新 id。 |
| `subject` | `"*"` 或对象 | 必填 | 授予对象（见下表）。 |
| `app` | 字符串 | 必填 | 应用 id 或 `*`（不能为空）。 |
| `space` | 字符串 | 必填 | 空间 id、`""`（默认空间）或 `*`（任意空间）。不能以 `(` 开头。 |
| `policy` | 字符串 | 必填 | 策略 id。 |
| `expiresAt` | 字符串 | 无 | ISO-8601 时刻，到期后绑定失效。 |
| `breakGlass` | 布尔 | `false` | break-glass 绑定（[安全模型](../guide/security-model.md)）。 |

`app` 和 `space` 区分大小写精确匹配。

| 授予对象（`subject`） | 平台 | 应用 | 租户 |
|---|---|---|---|
| `"*"`（`Anyone`，含匿名主体） | 是 | | 是 |
| `{"principal": "<id>", "tenant": "<tenant>"}` | 是（`tenant` 必填） | | 是（`tenant` 可省，默认本租户） |
| `{"role": "<id>"}`（可选 `"tenant"`） | | 是（无 `tenant` = 任意租户） | 是（无 `tenant` = 本租户） |

编译期拒绝：租户绑定指向其他租户、应用绑定指向其他应用、平台文档中的角色绑定、主体 id 以 `(` 开头的主体绑定（匿名请求请绑定 `"*"` 并判断 `subject.authenticated`）。

允许的 `policy` 目标：
- 本文档中的策略；
- 应用或租户文档中的平台策略（逐请求查找；运行时缺失则 Indeterminate `503`，除非有 DENY 匹配；控制面禁止悬空引用及删除被引用平台策略）；
- 应用权限策略（`perm:<appId>/<permission>`），仅限 `app:<appId>` 或 `app` 设为 `<appId>` 的租户文档（[租户的角色绑定](./role-permissions.md#tenant-role-bindings)）；
- `cosec:root`（仅 break-glass 绑定）；`cosec:platform-admin`（仅 `platform` 或 `tenant:(platform)`）；`cosec:tenant-admin` 与 `cosec:tenant-viewer`。

边界策略与 `cosec:blacklist` 不可绑定。break-glass 绑定仅限 `platform` 文档、授予对象须为 `(platform)` 主体，且必须带 `expiresAt`。单文档最多包含 **1,000** 条主体绑定。

## 附加策略 {#attachments}

主体可通过令牌 `policies` 声明或 `MembershipProvider` 直接附加策略（[认证](../integration/authentication.md)）。附加策略在所有应用和空间生效。目标策略必须设置 `attachable: true` 并定义在主体租户文档或 `platform` 中；否则求值为 Indeterminate（`503`），除非有 DENY 匹配。匿名主体没有附加策略。

## 目录 {#catalogs}

应用文档的 `catalog` 为控制台与生成器列出权限；带 `action` 的条目同时定义 `perm:<appId>/<id>`（单条不可附加 ALLOW 语句；见[简写权限](./role-permissions.md#short-form-permissions)）。

| 字段 | 类型 | 含义 |
|---|---|---|
| `groups` | 数组，必填 | 权限分组。 |
| `groups[].name` | 字符串，必填 | 分组名称。 |
| `groups[].description` | 字符串 | 展示说明。 |
| `groups[].spaced` | 布尔，默认 `false` | `true` 时简写权限在持有角色生效的任意空间生效；`false` 时附加 `{ "eq": ["scope.space", ""] }`（仅默认空间）。 |
| `groups[].permissions` | 数组，必填 | 权限条目。 |
| `groups[].permissions[].id` | 字符串，必填 | 权限 id（对应策略 `perm:<appId>/<id>`）。 |
| `groups[].permissions[].name`、`.description` | 字符串 | 展示元数据。 |
| `groups[].permissions[].action` | 动作模式或非空数组 | 内联定义权限。不能重复 `id`，也不能与同 id 手写策略共存。 |
| `groups[].permissions[].resource` | 同语句 `resource`；需配 `action` | 省略表示任意资源。 |

无 `action` 且无对应手写策略的条目仅用于展示，角色不可引用。

## 角色 {#roles}

应用文档（系统角色）与租户文档（自定义角色）中的紧凑角色定义；见[角色](./role-permissions.md#roles)。

| 字段 | 文档 | 类型 | 含义 |
|---|---|---|---|
| `id` | 两种 | 字符串，必填 | 文档内唯一；不为 `*`，不含 `@`。 |
| `app` | 租户 | 字符串，必填 | 合法应用 id。 |
| `space` | 租户 | 字符串 | 省略表示任意空间；否则为精确空间（`""` = 默认空间）；不能为保留 id。 |
| `name`、`description` | 两种 | 字符串 | 展示元数据。 |
| `permissions` | 两种 | id 数组，或 `"*"`（仅应用文档） | 目录权限 id 列表（可为空）。 |

展开时每个权限派生一条绑定（`role:<roleId>@<app>:<permission>`），排在手写绑定之后，指向 `perm:<app>/<permission>`，授予对象为该角色（`app` 为角色所属应用，`space` 为角色 `space` 或 `*`）。与手写绑定 id 冲突则编译失败；`role:` 为保留前缀。单文档最多派生 **50,000** 条绑定。

## 限流规则 {#rate-limit-rules}

有序数组 `rateLimits`，每份文档至多 **64** 条规则（[限流](./rate-limiting.md)）。被允许的请求每匹配一条规则即消耗一个许可。

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `id` | 字符串 | 必填 | `[A-Za-z0-9_.-]+`，文档内唯一。 |
| `action` | 动作模式或非空数组 | 必填 | 匹配的动作。 |
| `resource` | 资源模式或非空数组 | 任意资源 | 匹配的资源（裸资源类型编译失败）。 |
| `condition` | 条件 | 恒为真 | 按 DENY 极性匹配。 |
| `onMissing` | `"indeterminate"` 或 `"nomatch"` | `"indeterminate"` | 外部属性不可用：`indeterminate` 交给 `strictFailure`；`nomatch` 跳过规则（仅平台文档）。 |
| `key` | 属性路径 | 单一共享桶 | 决定分桶的 `String` 或 `Ip` 属性。`resource.var.<name>` 必须被每个资源模式捕获，取第一个使条件成立的模式的值。 |
| `permitsPerSecond` | 数字 | 必填 | `> 0`；`permitsPerSecond × windowSeconds <= 2⁶³`。 |
| `windowSeconds` | 整数 | `1` | `1`..`86400`（一天）。 |
| `strictFailure` | 布尔 | `false` | 限流器无法计数时，`true` 返回 `503`，`false` 跳过规则。 |

## 平台专属字段 {#platform-sections}

### 限制与属性 {#limits-and-attributes}

`limits` 配置编译期[条件限制](#limits)与控制面[条目预算](#entry-budgets)。`attributes` 声明文档可读取的外部属性：

```json
{ "path": "ext.geo.country", "type": "string" }
```

`path` 为 `ext.<provider>.<name>`（唯一）；`type` 为 `string`、`bool`、`stringSet` 或 `ip`。修改 `limits` 或 `attributes` 会触发所有宿主重新编译应用和租户文档，不再能编译的文档将失败即拒绝（控制面在检查此类变更时会发出警告）。

### 条目预算 {#entry-budgets}

`limits` 中的控制面预算，在提议、`:apply`、`:rollback`、`:rebase` 与 `:publish` 时强制执行（编译器和宿主不执行，因此已存储的超预算文档可继续提供服务）：

| 预算 | 默认值 | 约束 |
|---|---|---|
| `maxPolicies` | 10,000 | 手写策略 + 简写目录权限（带 `action`）。 |
| `maxStatements` | 20,000 | 上述策略的语句总数（每条简写权限计 1）。 |
| `maxRoleBindings` | 20,000 | 手写角色绑定 + `roles` 派生绑定（`"*"` 计入目录定义的全部权限）。 |
| `maxAnyoneBindings` | 1,000 | `subject: "*"` 绑定数。 |
| `maxChangeOperations` | 20,000 | 客户端提议的单次变更操作数（`:apply` 与 `:rollback` 受上述文档预算约束）。 |

计数在角色与简写展开后计算（主体绑定另有 1,000 条硬上限；见[性能](../architecture/overview.md#what-checking-a-change-costs)）。执行规则：

- **上限**：候选计数不得超过 `max(预算, 头部修订计数)`。
- **超预算**：将计数抬升至超出预算时返回 `422`（`$.policies` 或 `$.bindings` 处报 `V2` 发现），变更停留在草稿。
- **存量超预算文档**：已超预算的文档仍可修改或缩减；不提高任何超预算计数的变更可通过检查并附带 `V2` 警告。`:rollback` 对当前头部修订适用同一上限。
- **`maxChangeOperations`**：超出操作数上限的提议在授权和应用之前即返回 `400`。

### 边界 {#boundaries}

边界限定租户最高可获得的权限。仅在 `platform` 中以 `"boundary": true` 定义，仅含 ALLOW 语句（≤ 64 条），不可附加、不可绑定。`boundaries.default` 指定所有租户的默认边界；租户文档顶层的 `boundary` 字符串为该租户指定覆盖边界。`(platform)` 无边界。仅当租户边界中也有语句匹配时 Permit 才成立，否则转为 Deny（边界语句出错或目标边界缺失时转为 Indeterminate）。

注意：`boundary` 在策略对象中是布尔值，在租户文档顶层是字符串（平台边界策略 id）。

平台文档示例：

```json
{
  "schema": 2,
  "revision": 12,
  "publishedAt": "2026-11-01T08:00:00Z",
  "limits": { "maxCost": 128 },
  "attributes": [{ "path": "ext.geo.country", "type": "string" }],
  "boundaries": { "default": "boundary-standard" },
  "policies": [
    {
      "id": "deny-admin-outside-office",
      "statements": [
        {
          "effect": "deny",
          "action": "*",
          "resource": "http:path:/admin/**",
          "condition": { "not": { "cidr": ["environment.ip", ["10.0.0.0/8"]] } }
        }
      ]
    },
    {
      "id": "public-health",
      "statements": [{ "effect": "allow", "action": "http:GET", "resource": "http:path:/actuator/health" }]
    },
    {
      "id": "boundary-standard",
      "boundary": true,
      "statements": [{ "effect": "allow", "action": ["http:*", "order:*"] }]
    }
  ],
  "bindings": [
    { "id": "deny-admin", "subject": "*", "app": "*", "space": "*", "policy": "deny-admin-outside-office" },
    { "id": "health", "subject": "*", "app": "*", "space": "*", "policy": "public-health" },
    {
      "id": "ops-platform-admin",
      "subject": { "principal": "ops-1", "tenant": "(platform)" },
      "app": "*",
      "space": "*",
      "policy": "cosec:platform-admin"
    }
  ]
}
```

## 来源记录 {#provenance}

由控制面与 `cosec-migrate` 写入的审计元数据，不参与决策求值。

| 字段 | 含义 |
|---|---|
| `parent` | 被替换头修订的 `{"revision", "digest"}`（`digest` 为 `SHA-256:` + 64 位小写十六进制）；修订 1 无此字段。 |
| `change` | 生成该修订的变更 id。 |
| `kind` | `PUBLISH`、`ROLLBACK`、`BREAK_GLASS`、`EXPIRE`、`MIGRATE` 或 `BOOTSTRAP`。 |
| `publishedBy` | `{"tenant", "principal"}`。 |
| `approvedBy` | 需要审批时的审批人 `{"tenant", "principal"}` 数组。 |
| `shadow` | `{"window", "skipped"}`：影子窗口 id 或跳过标志。 |

## 发布文档 {#publishing-documents}

文档存储在 Redis 中，仅通过控制面（`cosec-control`）或 `cosec-migrate publish`/`bootstrap` 写入（[存储](../operations/storage.md)）。控制面在发布前完成校验、编译并支持影子试运行（[测试策略](./testing.md)）。

## JSON Schema {#json-schema}

[`schema/8.1/`](https://github.com/Ahoo-Wang/CoSec/tree/main/schema/8.1) 包含 8.1 版本线的 JSON Schema（站点发布于 `https://cosec.ahoo.me/schema/8.1/<file>`，亦即每个文件的 `$id`；早期版本线如 `schema/8.0/` 保留在各自路径且永不覆写）。`8.1` 指 CoSec 版本线，不同于文档中的 `schema: 2`。

| 文件 | 校验对象 |
|---|---|
| `cosec-snapshot-document.schema.json` | 平台、应用或租户文档 |
| `cosec-binding.schema.json` | 单个绑定 |
| `cosec-catalog.schema.json` | 应用目录 |
| `cosec-identity.schema.json` | 转发的 `CoSec-Identity` JSON 载荷 |
| `definitions.schema.json` | 共享定义 |
| `problem.schema.json` | 错误响应体（[Web 集成](../integration/web.md)） |

由于文档拒绝未知字段，请勿在文档内添加 `$schema`，而是在编辑器中映射（例如 VS Code `settings.json`）：

```json
{
  "json.schemas": [
    {
      "fileMatch": ["policies/*.json"],
      "url": "https://cosec.ahoo.me/schema/8.1/cosec-snapshot-document.schema.json"
    }
  ]
}
```

Schema 文件由 [`DocumentFormats`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/format/DocumentFormats.kt) 生成，并由一致性测试保证与编解码器一致。通过 JSON Schema 校验是必要但不充分条件——Schema 无法校验文档种类一致性、id 唯一性、跨文档引用、时区或日历日期合法性、`from != to` 与 `notBefore < notAfter`、路径变量作用域或条件操作数类型；请通过编译校验这些规则（[校验策略](./testing.md#validating-policies)）。

**下一步：** 按角色而非按主体授予权限，见[角色权限](./role-permissions.md)。
