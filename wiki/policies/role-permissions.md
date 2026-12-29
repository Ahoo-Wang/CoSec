---
title: "Role Permissions"
description: "Describe an app's permissions in its app document and grant them to roles, per app and per space."
---

# Role Permissions

For product teams and administrators managing access through roles rather than per-principal policies. This guide shows
how an app describes its permissions once, how they are granted to roles, and how grants are scoped to an app and a
space. Field syntax is defined in the [policy language](./language.md).

An app publishes one **app document**: a catalog of permissions, permission policies, and the roles and bindings that
grant them. Catalog entries can define simple permissions inline ([short-form permissions](#short-form-permissions)),
and [roles](#roles) group permissions under one id. A principal's token (or `MembershipProvider`) declares which roles
it holds in which spaces; a request receives what role bindings grant to the roles it holds in the request's space.
Tenants can add their own roles and bindings in their tenant documents.

## App documents

The app document for app `order` has the key `app:order`. It holds a [catalog](#permission-catalogs),
[permission policies](#permission-policies), [roles](#roles), and [role bindings](#granting-permissions-to-roles), and
may hold [rate limit rules](./rate-limiting.md); it defines no other policies and binds nothing except roles.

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

A request reads its app document when the principal holds at least one role in the request's space, or when the tenant's
document binds one of the app's permission policies to `Anyone` or a principal
([Tenant role bindings](#tenant-role-bindings)). The app comes from the credential and must match the host's when the
host declares one (gateway route metadata `cosec-app-id`, else `cosec.authorization.scope.app-id`; see
[Apps](../integration/authentication.md#apps) and [Trust boundaries](../guide/security-model.md#trust-boundaries)). A
request without an app reads no app document, so no app role binding applies.

## Permission catalogs

`catalog` organizes an app's permissions into named groups for admin consoles ([fields](./language.md#catalogs)). An
entry with `action` defines its permission inline ([short-form permissions](#short-form-permissions)). Entries without
`action` are metadata only: they do not participate in evaluation, and CoSec does not require a matching policy.
`spaced` on a group controls where its short-form permissions apply.

## Permission policies

Each permission is a policy named `perm:<appId>/<permission>` (for example `perm:order/read`). Its statements work like
any other policy, with three constraints:

- Only the app's own document defines its permission policies, and every policy in an app document must be one.
- A permission policy cannot be attachable; it is reached only through bindings.
- Platform and tenant documents define no permission policies.

## Granting permissions to roles

A role binding in an app document grants a policy to a role:

| Field | In an app document |
|---|---|
| `subject` | `{"role": "<roleId>"}` for that role in any tenant, or `{"role": "<roleId>", "tenant": "<tenantId>"}` for one tenant. |
| `app` | The app's own id, or `*`. Scoping to another app does not compile. |
| `space` | A space id, `""` for the default space, or `*` for any space. |
| `policy` | One of the app's permission policies, or a platform policy. Another app's permission policy does not compile. |

Role ids are matched exactly, including case.

## Role grant scope

A role binding applies to a request when all five conditions hold:

1. The principal holds the role in the request's space ([Spaces](#spaces)).
2. The binding's `app` is `*` or equals the request's app.
3. The binding's `space` is `*` or equals the request's space (`""` is the default space).
4. The binding names no `tenant`, or equals the principal's tenant.
5. It has not expired (`expiresAt`).

| Binding `space` | Applies in |
|---|---|
| `""` | the default space only |
| `"team-a"` | space `team-a` only |
| `"*"` | every space in which the principal holds the role |

`*` widens only where a binding applies, never which roles count: a role held in the default space does not apply in
`team-a`, even through a `space: "*"` binding. Because an app document is read only for its own app, `app: "*"` and the
app's own id behave identically inside it.

## Spaces

A request's space comes from `CoSec-Space-Id`; when absent, it is the default space `""`. A principal's roles come from
the token's `roles` claim (or `MembershipProvider`): `viewer` is held in the default space, `clerk@team-a` in space
`team-a` ([Authentication](../integration/authentication.md)).

| Token `roles` | Request space | Roles that count |
|---|---|---|
| `["viewer", "clerk@team-a"]` | default | `viewer` |
| `["viewer", "clerk@team-a"]` | `team-a` | `clerk` |
| `["viewer", "clerk@team-a"]` | `team-b` | none: request is refused |

A request declaring a space where the principal holds no role is refused with `403` (`scope-rejected`), never evaluated
in the default space; an anonymous request declaring a space gets `401`. `*` is never a space id. See
[Trust boundaries](../guide/security-model.md#trust-boundaries) for why client-supplied spaces are safe.

## Tenant role bindings

A tenant grants roles in its own tenant document without touching the app document:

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

- A role subject without `tenant` means that role in this tenant; naming another tenant does not compile.
- `policy` may name one of the tenant's own policies, a platform policy, or an app's permission policy. Binding an app's
  permission policy requires `app` to equal that exact app (otherwise compilation fails); the policy is then resolved
  from that app document during evaluation.
- A tenant document may also bind an app's permission policy to `Anyone` or a tenant principal, scoped to that exact
  app. Any request in that app then reads the app document regardless of the principal's roles, so the binding's DENY
  or ALLOW and the app document's [rate limit rules](./rate-limiting.md) apply.
- Tenant role bindings follow the same [scope rules](#role-grant-scope).

## Choosing a form {#choosing-a-form}

Permissions and roles each have a compact form and an explicit form, and one document may mix both. Prefer the compact
form unless you need features only the explicit form supports:

| Goal | Prefer | Use explicit form when |
|---|---|---|
| Permission allowing one action on a resource | [Short-form catalog entry](#short-form-permissions) (`action`, optional `resource`) | You need a condition, DENY, or multiple statements: write a [permission policy](#permission-policies). An entry cannot have both. |
| Named set of permissions for a role | [`roles`](#roles) entry (system roles in app document; custom roles in tenant document) | You need `Anyone`, a principal subject, `expiresAt`, break-glass, or one policy bound to multiple roles: write [bindings](#granting-permissions-to-roles). |
| Permission active in every space | `"spaced": true` on the catalog group (short form); hand-written policy + `"space": "*"` binding | |
| Permission active in the default space only | Non-`spaced` group (short form); hand-written `"space": ""` binding | |

A short-form permission in a non-`spaced` group automatically adds `{ "eq": ["scope.space", ""] }`. A `roles` entry
derives bindings scoped to the role's `space` (in tenant documents) or `"*"` when omitted.

## Short-form permissions

A catalog entry with `action` defines `perm:<appId>/<id>` inline: one ALLOW statement for that `action` and optional
`resource`, not attachable.

```json
{
  "catalog": {
    "groups": [
      {
        "name": "Warehouse",
        "permissions": [{ "id": "warehouse.read", "name": "Read warehouses", "action": "wms:warehouse.read" }]
      },
      {
        "name": "Inbound",
        "spaced": true,
        "permissions": [
          { "id": "inbound.ship", "name": "Ship", "action": "wms:inbound.ship", "resource": "inbound/{id}" }
        ]
      }
    ]
  }
}
```

A permission in a non-`spaced` group applies only in the default space (via `{ "eq": ["scope.space", ""] }`); one in a
`spaced` group applies in any space where a holding role applies, including the default space.

- **One definition per permission**: combining an `action` catalog entry with a hand-written policy of the same id fails
  compilation. `spaced` does not affect hand-written policies; write space restrictions directly in the policy or
  binding.
- **Resolvable actions**: use an action produced by a [route map](./language.md#route-maps), OpenAPI generator, or
  programmatic check (or direct HTTP such as `"action": "http:GET"`, `"resource": "http:path:/orders/**"`).
- **Display-only entries**: an entry with neither `action` nor a matching policy is metadata only and cannot be listed
  in a role.

## Roles

A role entry carries an `id`, optional display metadata, and the permissions it holds (possibly empty). Principals hold
it through their token's `roles` claim or `MembershipProvider` just like any other role.

App documents define **system roles**:

```json
{
  "roles": [
    { "id": "wms.clerk", "name": "Clerk", "description": "Works the warehouse", "permissions": ["warehouse.read"] },
    { "id": "wms.admin", "name": "Administrator", "permissions": "*" },
    { "id": "wms.draft", "name": "To be set up", "permissions": [] }
  ]
}
```

Tenant documents define **custom roles**, each scoped to one app:

```json
{
  "roles": [
    { "id": "night-shift", "app": "wms", "name": "Night shift", "permissions": ["warehouse.read"] },
    { "id": "wh-01-keeper", "app": "wms", "space": "wh-01", "name": "Keeper of warehouse 1", "permissions": ["inbound.ship"] }
  ]
}
```

| Field | Documents | Meaning |
|---|---|---|
| `id` | both, required | Unique in the document. Cannot be `*` or contain `@` (which separates role and space in memberships). Prefer opaque ids. |
| `app` | tenant, required | App the role belongs to; the role grants only in that app. |
| `space` | tenant, optional | Absent: any space where a member holds the role. Present: only that space (`""` is the default space); cannot be a reserved id. |
| `name`, `description` | both, optional | Display metadata. |
| `permissions` | both, required | Array of catalog permission ids (may be empty). `"*"` (every permission defined in the catalog) is allowed only in app documents. |

Key rules and warnings:

- **System roles** apply to every tenant in any space where a member holds them (spaces belong to tenants, so system
  roles declare no `space`).
- **`"*"` tracks the catalog**: permissions added later flow to the role automatically and appear as new bindings in the
  change diff and approval. Tenant roles cannot use `"*"`, so an app publish never widens tenant roles unseen.
- **Missing permissions**: referencing an undefined permission fails compilation in an app document. Because tenant
  documents compile independently, the control plane reports it as a `REFERENCES` finding; on the data plane, a missing
  permission makes evaluation Indeterminate (fail closed).
- **Space & id warnings**: a tenant role with a non-empty `space` that lists a short-form permission from a
  non-`spaced` group triggers a warning (it can never match there). A tenant role reusing an app system role id triggers
  a warning too (a member holding it receives the union of both).
- **Cross-app system role ids**: memberships carry `role@space` without an app. With a `MembershipProvider` or an
  unbound token, holding a role applies in every app that defines that id (a token bound to one app applies only there).
  Defining a system role id already used by another app emits a warning naming the other apps; prefix role ids with the
  app (such as `wms.clerk`) unless cross-app sharing is intentional.
- **No `expiresAt`, break-glass, principal, or `Anyone`**: use [bindings](#granting-permissions-to-roles) for those.
  Roles and explicit bindings for the same role id combine as a union.

Roles are stored in compact form, but every reader expands them first into derived bindings
(`role:<roleId>@<app>:<permission>`) after hand-written bindings: compilation, grant analysis, reference index, diff,
`simulate`, `explain`, and `analyze` all inspect the expanded form. Derived bindings count toward
[`maxRoleBindings`](./language.md#entry-budgets) (20,000 default), and short-form catalog permissions count toward
`maxPolicies` and `maxStatements`; exceeding a control-plane budget keeps a change in draft. Beyond budgets, roles may
derive at most **50,000** bindings per document (more fails compilation at `$.roles`).

### What a grantor needs

`putRole` requires `cosec:write` on `doc/tenant/<t>/role/<id>`. If it adds derived bindings, it also requires
`cosec:grant` on that scope; `removeRole` and permission-shrinking `putRole` need only `cosec:write`. Likewise, a
`putCatalog` or `putPolicy` that causes a `"*"` role to derive a new binding requires `cosec:grant` for what the role
now derives. Administrators can therefore be scoped narrower than `cosec:tenant-admin`:

| Administrator | `cosec:write` | `cosec:grant` |
|---|---|---|
| Permission editor | `doc/tenant/<t>/role/*` | `scope/<t>/*/*` |
| Space administrator | `doc/tenant/<t>/role/*` | `scope/<t>/wms/wh-01` |

[Grant analysis](./testing.md#approval) evaluates a role per permission, and `NOT_COVERED` names the unproven one:

| What the role grants | Effective scope | Grantor must hold the permission |
|---|---|---|
| Non-`spaced` permission | Default space | In the default space |
| Any permission on a role with `space: S` | `S` | In `S` |
| `spaced` permission on a role without `space` | Every space | In every space (via an attachment or `space: "*"` principal binding) |

A permission held via a role counts only in the spaces where the role is held, so it never covers "every space": the
third row reports `UNKNOWN` and routes to approval.

Model a tenant owner as an attachment: the token's `policies` claim names an attachable policy, which grant analysis
counts across every app and space. Who holds ownership stays in the identity system and needs no document changes.

## Syncing roles from an external source

When an external system (such as an event-sourced identity service) owns roles and permissions, treat CoSec documents as
a downstream projection and still write **only through the control plane** (writing Redis directly skips validation,
compilation, and audit).

| Source event | Control-plane operation |
|---|---|
| Role permissions updated | `putRole` without `ifMatch` |
| Role deleted | `removeRole` |
| App permissions updated | `putCatalog` |
| Periodic reconciliation | `apply` with `REPLACE` when the source is the sole writer (`MERGE` adds/updates without deleting; omitted entries remain and trigger a `WARNING`) |

- Run each change through `propose`, `skip-shadow`, `publish` (`ControlClient.proposeAndPublishWithoutShadow`). For
  tenant roles, authenticate as a service principal holding the [role class](./testing.md#the-role-class)
  (`cosec:manage-roles`, `cosec:write`, and `cosec:skip-shadow` on tenant documents, plus `cosec:grant` on their
  scopes). Its roles-only changes need no human approver and record the class in the change history. Roles belonging to
  the control plane's own app (`cosec.control.app-id`) are excluded from the class (adding or removing them always waits
  for a person), and any other change (such as an app catalog) goes through normal grant analysis and human approval:
  neither `ControlService` nor the service port grants trust-root status regardless of the declared caller
  ([Testing policies](./testing.md#approval)).
- `putRole` replaces the role whole, so replaying it is idempotent; retry on `409` conflict.
- `skip-shadow` claims the document's staging slot, which conflicts with an active shadow window: avoid concurrent human
  edits and automated sync on the same document.

## Storing catalogs and grants

App documents belong to the platform: only `(platform)` principals may modify them, while tenant principals modify only
their own tenant document. Publish through the control plane either whole (`POST /documents/app:order:apply`) or per
entry (`putCatalog`, `putPolicy`, `putBinding`, `putRole`), or seed a first revision with `cosec-migrate publish`. See
[Testing policies](./testing.md) and [Storage](../operations/storage.md).

## Generating a catalog from OpenAPI

With `cosec-openapi` and springdoc, the `cosecServiceGenerator` actuator endpoint generates both artifacts from
springdoc's scanned OpenAPI document:

- `cosecServiceGenerator/routes` — the [route map](./language.md#route-maps).
- `cosecServiceGenerator/app` — the app document.

Mapping rules:

- **Service name**: `info.x-cosec-service`, else `info.title`.
- **Action**: `x-cosec-action`, else `<service>:<operationId>`. (For `app`, every action's service prefix must match
  `<service>`.)
- **Resource**: `x-cosec-resource`, else `<service>/{<var>}/...` with every path variable in order (for example
  `/users/{id}/avatar/{size}` becomes `user/{id}/{size}`; `<service>` when there are no variables).
- **Route path**: the operation's `servers` path (falling back to the Path Item's, then the document's) prepended to the
  operation's path, with the Spring context path (`server.servlet.context-path`, `spring.webflux.base-path`) stripped so
  routes match what CoSec authorizes (for example server `https://api.example.com/api/v1` + `/orders/{id}` yields
  `/api/v1/orders/{id}`). Springdoc's synthetic `Generated server url` (cached from the last API-docs request) is
  ignored, so without explicit servers routes sit at the application root.
- **Catalog**: one group per operation's first tag (`default` if untagged), with one
  [short-form permission](#short-form-permissions) `<verb>` per action allowing it on any resource (policy
  `perm:<service>/<verb>`). Groups default to non-`spaced` (default space only); add `"spaced": true` for apps that use
  spaces ([Apps with spaces](../scenarios/spaces.md)). No roles or bindings are generated — add them, review, and
  publish.

Generation fails rather than guessing when:

- springdoc serves no single OpenAPI document or scanned zero operations;
- an operation lacks both `operationId` and `x-cosec-action`, repeats an `operationId`, or collides with another
  operation on the same request;
- multiple servers have different paths, or a server path contains a server variable, relative path, or dot segment;
- an OpenAPI 3.1 Path Item `$ref` does not target `#/components/pathItems/<name>` in the same document, points to a
  missing target, loops, or has sibling operations alongside `$ref`.

Worked examples with runnable documents: [System and custom roles](../scenarios/roles.md),
[Apps with spaces](../scenarios/spaces.md), [A tenant owner](../scenarios/tenant-owner.md), and
[Roles from an external source](../scenarios/external-source.md).

**Next:** limit how often allowed requests may run, in [Rate limiting](./rate-limiting.md).
