# Bindings, App Catalogs, Roles, Spaces, Boundaries and Break-Glass

## Bindings

`"[subject] is subject to [policy] in [app] and [space]"`:

```json
{ "id": "editor-read", "subject": { "role": "editor" }, "app": "order-service", "space": "*", "policy": "perm:order-service/read" }
```

- `subject`: `"*"` (anyone, anonymous included), `{"principal": "...", "tenant": "..."}` or
  `{"role": "...", "tenant": "..."}`. A principal id beginning with `(` does not compile (`DOC-11`): the anonymous
  principal matches no principal binding.
- `app`: an app id or `"*"` (never empty). `space`: a space id, `""` for the default space only, or `"*"` for any space.
  A space id beginning with `(` is CoSec's: a binding in one does not compile.
- `expiresAt` (ISO instant): the binding stops applying then. `breakGlass`: see below.

Where each binding may live:

| Document | Subjects | Policies it may bind |
|---|---|---|
| Platform | `*`, principals (tenant required); no roles | its own policies, built-ins |
| App | roles only (tenant absent = any tenant); app must be this app or `*` | its own `perm:<app>/...` policies |
| Tenant | `*`, principals and roles of this tenant (tenant may be omitted) | its own, the platform's, and `perm:<app>/...` scoped to exactly that app |

A request reads an app's document when the principal has a role in the request's space, or when its tenant's document
binds one of that app's `perm:` policies to `*` or to a principal: such a binding resolves for a principal without roles
too, and the app document's rate limit rules then apply to the request.

A document binds at most 1,000 principals: grant users through roles in tokens or a membership provider, not principal
bindings. Binding ids are unique per document. A tenant may not define a policy id the platform also defines: such an id
is ambiguous and requests needing it fail closed.

## App documents, catalogs and roles

Write a permission as a catalog entry with `action` (and optional `resource`), and grant it through `roles`: no policy
and no binding per permission.

```json
{
  "schema": 2, "revision": 1, "publishedAt": "2026-10-28T00:00:00Z",
  "catalog": { "groups": [
    { "name": "Orders", "permissions": [
      { "id": "order.read", "name": "Read orders", "action": "order:read" } ] },
    { "name": "Shipping", "spaced": true, "permissions": [
      { "id": "order.ship", "name": "Ship orders", "action": "order:ship", "resource": "order/{orderId}" } ] } ] },
  "roles": [
    { "id": "viewer", "name": "Viewer", "permissions": ["order.read"] },
    { "id": "clerk", "name": "Clerk", "permissions": ["order.read", "order.ship"] },
    { "id": "admin", "name": "Administrator", "permissions": "*" } ]
}
```

- An entry with `action` is the policy `perm:<appId>/<id>` (one ALLOW statement, never attachable); in a group that is
  not `spaced` it applies only in the default space, in a `spaced` one in any space a role holding it applies in.
- An entry with `action` may not coexist with a hand-written policy of its id: write a policy (`perm:<appId>/<id>`, no
  `catalog` action) only for a condition, a DENY or several statements. An entry with neither is for UIs only and no
  role can list it.
- A **system role** (app document) names no `app` or `space`, applies to every tenant, and may list `"*"`; a **custom
  role** (tenant document) names its `app` (required), optionally one `space`, lists permissions only, and applies to
  that tenant.
- A role id is not qualified by its app in a membership (`role@space`): a member whose roles come from a provider or a
  token bound to no app holds a role in every app defining its id, and an app change defining a system role another app
  defines is warned (`ROL-12`); prefix role ids with the app (`wms.clerk`) when that is not meant.
- Roles expand into bindings (`role:<roleId>@<app>:<permission>`) before anything reads them; hand-written `bindings`
  still work, with `{"role": ...}` subjects, and both may grant a role. Without spaces write nothing about them: no
  `spaced`, no `space`, no `@` in token roles, no `CoSec-Space-Id`.
- `cosec-openapi` generates a route map and an app document of short-form permissions
  (`GET /actuator/cosecServiceGenerator/routes` and `/app`); its groups are not `spaced`, so set `"spaced": true` on
  groups of an app using spaces.

Reference: https://cosec.ahoo.me/policies/role-permissions, https://cosec.ahoo.me/scenarios/simple-mode (and following
scenarios), and https://cosec.ahoo.me/guide/model.

## Boundaries and break-glass

- **Boundary:** a platform policy with `"boundary": true`, ALLOW statements only (at most 64), never bound or attached.
  `boundaries.default` in the platform names the one holding every tenant; a tenant document's `boundary` (written only
  by platform administrators) names another (the platform tenant has none). A permit stays a permit only if a boundary
  statement matches.
- **Break-glass:** a platform binding with `"breakGlass": true` and `expiresAt`, binding a principal of the `(platform)`
  tenant; the only way to bind `cosec:root`. Request it through the control plane (`POST /break-glass`), never by
  editing a document.
