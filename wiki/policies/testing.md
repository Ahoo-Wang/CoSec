---
title: "Testing Policies"
description: "Change policies safely through the control plane: validation and compile errors, simulate and explain, shadow windows, approval, publishing, rollback and access reviews."
---

# Testing Policies

For policy authors and reviewers shipping policy changes to production. Every live document change flows through the
control plane, which validates and compiles candidates, optionally tests them against live traffic in a shadow window,
requires a second person's approval whenever it cannot prove a grant safe, and publishes atomically. This guide covers
both that control-plane workflow and offline testing with `cosec-testkit`. Document field syntax lives in the
[policy language](./language.md).

## Prove it with a test {#prove-it-with-a-test}

Before a document reaches the control plane, prove what it decides in your build using the same engine that runs in
production. `cosec-testkit` covers three levels:

| Goal | Tool | Section |
|---|---|---|
| Assert permit/deny outcomes with scenario files alongside documents | `PolicyTestKit` | [Testing decisions](#testing-decisions) |
| Test status codes, problems, listeners, or handlers reading `SecurityContext` behind a real pipeline | `PipelineFixture` | [Testing your code against a real pipeline](#testing-your-code-against-a-real-pipeline) |
| Unit-test handlers or functions that read `SecurityContext` | `PermittedRequest` | [Testing your application](#testing-your-application) |

You can also validate and compile documents directly with `cosec-document` ([Policies in CI](#policies-in-ci)). The
sections below cover changing live documents through the control plane.

## The control plane

The `cosec-control` module (requiring `cosec-cocache`, since documents live in Redis) serves an HTTP API under
`{cosec.control.http.base-path}/v1` (default `/cosec/control/v1`). Configuration lives under `cosec.control.*`
([Configuration](../operations/configuration.md)); storage layout and initial bootstrap live in
[Storage](../operations/storage.md).

Every control request first passes through the host's data-plane pipeline (which authenticates and must permit the API
path), and is then authorized again as that principal inside `cosec.control.app-id` (default `cosec-control`) with a
`cosec:<verb>` action on the target document (`doc/platform`, `doc/app/<appId>`, `doc/tenant/<tenantId>`) or entry.
Because entry ids are single resource path segments, changes cannot put ids containing `/` (except the `/` after the
app in `perm:<app>/<id>`, which rules reach as `perm:<app>/*`; neither `<id>` nor a catalog permission id may contain
`/`). Before any policy runs, tenant isolation enforces a hard rule: tenant principals act only on their own tenant
document, while `platform` and `app:*` documents belong to `(platform)` principals.

| Step | Required actions |
|---|---|
| Read document, history, diff | `cosec:read` |
| Propose, `:apply`, `:rebase` | `cosec:write` on each entry put or removed; `cosec:grant` on the scope of each binding put and each role that derives new bindings (`:apply` and `:rollback` also need `cosec:read`) |
| Start shadow window, publish | `cosec:publish` (`cosec:breakglass` for break-glass requests or revokes) |
| Skip shadow window | `cosec:skip-shadow` |
| Approve, reject | `cosec:approve` |
| `simulate`, `explain`, `analyze` | `cosec:simulate` / `cosec:explain` on the deciding tenant document (`(0)` for anonymous requests); `cosec:analyze` on the queried tenant document |

`cosec:grant` is evaluated on `scope/<tenant>/<app>/<space>` (`*` for wildcard app/space; `(default)` for the default
space, e.g. `scope/acme/order/(default)` — space ids starting with `(` are reserved by CoSec).

Built-in operator policies:
- `cosec:platform-admin` — all control actions on all documents.
- `cosec:tenant-admin` — `read`, `write`, `grant`, `publish`, `simulate`, `explain`, `analyze`, `shadow-read`, and
  `skip-shadow` on the principal's own tenant document.
- `cosec:tenant-viewer` — same as `cosec:tenant-admin` without `write`, `grant`, `publish`, and `skip-shadow`.

| Method and path | Purpose |
|---|---|
| `GET /documents?kind=tenant\|app&after=&limit=` | List tenant or app documents ([Listing documents](#listing-documents)). |
| `GET /documents/{key}` | Current revision (`platform`, `app:<appId>`, or `tenant:<tenantId>`). |
| `GET /documents/{key}/revisions?before=&limit=` | Revision history, newest first (`limit` 1–200, default 20). |
| `GET /documents/{key}/revisions/{revision}` | Retained revision (`410` if expired/reclaimed). |
| `GET /documents/{key}/diff?from=&to=` | Added, removed, and changed policies/bindings of the [expanded](./role-permissions.md#roles) documents, raw `roles`, and `sections` (differing sections among `catalog`, `boundary`, `limits`, `attributes`, `rateLimits`, in that order; `[]` if none). |
| `GET /documents/{key}/revisions/{revision}/propagation` | Rollout progress across instances ([Propagation](#propagation)). |
| `POST /documents/{key}:apply`, `POST /documents/{key}:rollback` | Propose a whole-document change or rollback to an earlier revision. |
| `POST /changes`, `GET /changes/{id}` | Propose or read a change. |
| `POST /changes:check`, `POST /documents/{key}:check` | Dry-run validation and grant analysis ([Checking without proposing](#checking-without-proposing)). |
| `GET /changes?document=&state=&after=&limit=` | Open changes by document, state, or both ([Finding open changes](#finding-open-changes)). |
| `POST /changes/{id}:rebase`, `:shadow`, `:skip-shadow`, `:approve`, `:reject`, `:abandon`, `:publish` | Advance a change through its lifecycle. |
| `POST /break-glass`, `POST /break-glass/{change}:approve`, `DELETE /break-glass/{bindingId}?reason=` | Request, approve, or revoke break-glass ([Security model](../guide/security-model.md#break-glass)). Revoke returns `200` only after the binding stops granting, `404` if absent, and `409` otherwise including for non-break-glass bindings ([Taking a busy slot](#taking-a-busy-slot)). |
| `POST /simulate`, `POST /explain`, `POST /analyze` | Read-only decision simulation, historical trace, or access review. |
| `GET /instances` | CoSec instances that reported status in the last hour ([The readers of the store](#instances)). |

Path parameters (`{key}`, `{id}`, `{revision}`, `{bindingId}`) are percent-decoded once after splitting on `/`:
`tenant:acme%20west` decodes to `acme west`, `tenant%3Aacme` to `tenant:acme`, `%2F` stays inside one segment, `+`
stays `+`, and `%2520` decodes to `%20`. Malformed escapes (`%zz`, lone `%`, invalid UTF-8) return `400`. Fixed route
segments (`documents`, `revisions`, `:apply`) match literally, and only exact paths are served (trailing `/` is `404`;
empty segments are `400` in the pipeline).

**Errors and limits**:
- All errors use `application/problem+json`. Statuses `400`, `409`, `410`, `412`, `422`, and `428` explain the request
  in `detail` (never raw exception messages); `401`, `403`, `404`, `500`, and `503` omit `detail` so refusals never leak
  existence. Unauthenticated requests (even if permitted by the pipeline) return `401` before reading the body. Any
  unpaired UTF-16 surrogate in path, query, or body returns `400` before routing. Undecodable stored documents return
  `500`; undecodable change records return `503` without detail. Detailed reasons are logged at `INFO` with `requestId`
  ([Troubleshooting](../operations/troubleshooting.md#control-plane-errors)).
- `409` responses include a machine-readable `conflict` field (`contract/control/conflict.json` — read `conflict`, not
  `detail`): `BASE_MOVED`, `SLOT_HELD` (names holder in `heldBy`), `STATE`, `CANDIDATE_MOVED`, `WINDOW_OPEN`,
  `WINDOW_BLOCKED`, `CONTENDED`, `EXISTS`, or `OPEN_LIMIT` (names oldest in `heldBy`).
- **Open-change cap**: each document holds at most `cosec.control.revisions.max-count` (default 50) open changes and at
  most `max-count` × 8 MB (400 MB default) combined open-change size; a single change record exceeding 18 MB is rejected
  with `422`. At the cap, the caller's own oldest failed `DRAFT` is auto-abandoned to make room (no other change is
  auto-abandoned, and break-glass bypasses the cap). Each document retains its latest `max-count` ended changes; hourly
  reclamation removes ended changes older than `min-age` whose published revision is no longer retained (after which
  `GET /changes/{id}` returns `404`, while retained revisions preserve `provenance`).

## Validating policies

Every proposal is checked against the document's current head before becoming `CHECKED`. Results appear in `findings`
with `check`, JSON `path`, `message`, HTTP `status`, and `severity`:

| Check | Status | What it catches |
|---|---|---|
| `V1` | 400 | Candidate fails to decode as a document. |
| `V2` | 400, 422, 503 | Document exceeds 8 MB; count raises above a platform [entry budget](./language.md#entry-budgets) (`422` at `$.policies` or `$.bindings`; pre-existing over-budget counts not raised emit a `WARNING`); reserved id prefix (`cosec:`, `g:`, `r:`, `role:`); put entry id contains `/` (`422`, except the `/` after app in `perm:<app>/<id>`); tenant policy collides with a platform policy id without being an exact copy (ignoring `nomatch` DENY confirmations; exact copy is step 1 of the [partition plan](../operations/upgrading.md#partition-plan)); platform policy collides with a tenant's defined/bound policy or changes while a tenant holds a copy (`503` if that tenant document is unreadable); binding uses an invalid app id (`400` at `$.bindings[i].app`). |
| `COMPILE` | 422 | Policy, condition, pattern, binding, or rate limit fails compilation under platform limits/attributes and the control host's `AttributeProvider`s. |
| `REFERENCES` | 422 | Dangling policy reference or bound boundary; platform/app change removes a referenced policy (including derived short-form permissions) or flips a referenced policy/boundary flag; platform/app base head exceeds the role grant limit so removals cannot be compared; tenant `boundary` does not name a platform boundary. |
| `OPERATION` | 422 | Operation removes a non-existent entry or writes a section invalid for the document kind. |
| `IF_MATCH` | 412 | Entry digest no longer matches `ifMatch`. |
| `V3` (warning) | | Platform `limits` or `attributes` changed: all instances will recompile app/tenant documents, failing closed on any that no longer compile. |
| `REFERENCES` (warning) | | Role shadowing or dead permissions: tenant role shares an app system role id; app system role shares an id with another app (other apps' heads are not pinned in `checkedWith`, and unreadable app docs emit a warning); spaced tenant role lists a default-space-only short-form permission ([Roles](./role-permissions.md#roles)). |
| `ROUTES` (warning) | | `http:` DENYs or rate limit rules bypassed by mapped service routes ([Route maps](../scenarios/route-maps.md)); reports count and first five. Requires [`cosec.control.analysis.route-maps`](../operations/configuration.md#control-plane) (otherwise warns that no route maps were configured). |

Any `ERROR` finding leaves the change in `DRAFT` (cannot be staged or published; propose a new change to fix). Clean
changes become `CHECKED`. Nothing affects enforcement until `:publish`, which recompiles against current heads.

### Checking without proposing {#checking-without-proposing}

`POST /changes:check` (same body as `POST /changes`) and `POST /documents/{key}:check` (same body as `:apply`) run the
full validation and grant-analysis pipeline without persisting anything (`contract/control/change-check.json`): they
return `state` (`CHECKED` or `DRAFT`), `findings`, `escalations`, and `base` (no `candidate`, because confirming a
lapsing DENY embeds the change id). They take no staging slot, allocate no change id, and emit no change event.

Checks enforce the exact same authorization and `409 BASE_MOVED` rules as proposals (available on the service port and
via `ControlService.check` / `checkApply` and `ControlClient.check` / `checkApply` for tenant documents). A passing
check is not a lock: the head may advance before you propose.

## Simulating a request

`POST /simulate` evaluates a described request against current documents and optionally a change's candidate:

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

| Field | Meaning |
|---|---|
| `tenant` | Required: deciding tenant (`(0)` for anonymous requests). |
| `principal` | Principal id; omit for anonymous requests (decided on `(0)`; naming any other tenant on an anonymous request returns `400` after `cosec:simulate` on `(0)` is checked). |
| `roles`, `policies` | Memberships (`role` or `role@space`) and attached policy ids. |
| `app`, `space` | Declared scope; space membership is checked exactly as on the data plane. |
| `action` | Required, `service:verb` (`http:GET` for unmapped HTTP). `http:HEAD` runs as `http:GET`; lowercase `http` verbs return `400`. |
| `resource` | Required: `type/id`, or a `/`-prefixed HTTP path normalized as in the pipeline (disallowed paths or over-length typed ids return `400`; `;` path parameters are stripped). |
| `remoteIp`, `time` | Client IP and ISO instant (default: now). |
| `principalBindings`, `breakGlass` | Boolean flags controlling credential capabilities (both default `true`, matching CoSec tokens). For an API key, set `breakGlass: false`; for a role-capped API key, set `principalBindings: false` too (attachments and principal ALLOWs stop granting while their DENYs still apply). Always set both explicitly for non-token credentials so simulations never over-report Permits. |

Response fields: `enforced`, optional `candidate`, and `differs`. Each decision reports `Permit`, `Deny`,
`Indeterminate` (with `cause`), or `Rejected` (with `reason`: `APP_MISMATCH` or `SPACE_NOT_MEMBER`), plus `by` and the
evaluation trace. Statements from documents the caller may not read are omitted and counted in `redacted`. `differs`
compares both outcomes (including failure kind and message).

- **Document selection**: reads `platform`, the tenant document, and `app:<app>` when the request holds roles in that
  app or the tenant document binds one of that app's permission policies to `Anyone` or a principal (for tenant
  candidates, determined by the candidate). An uncompilable tenant document reads as unresolved; passing a `candidate`
  for a document the request does not read returns `400`.
- **Headers & external attributes**: conflicting duplicate values for any header read by the evaluated documents return
  `400` without naming the header (identical repeats collapse to one value). Simulations carry no token attributes and
  fetch no `ext.*` attributes (statements follow `onMissing`).
- **Compilation cache**: the control host caches decoded/compiled heads and retained revisions by digest (shared across
  `simulate`, `explain`, `analyze`, and lock-out checks), bounded to 1/3 of the snapshot heap share (~170 MB at 2 GiB
  heap; each document weighs `4×` stored size decoded plus `8×` per compiled platform form, up to 2). Documents over
  half the cache (~7 MB stored at 2 GiB) are never cached and compile per call. Protect compute-heavy routes with a
  per-tenant rate limit ([Rate limiting](./rate-limiting.md#the-control-api)).

## Debugging a decision with explain

`POST /explain` accepts the same `request` (with the same authorization and validation as `simulate`) plus optional `at`
revisions from an audit event (`{"platform": 12, "app": 3, "tenant": 4}`). It evaluates against those retained
revisions (returning `410` without naming document or revision if any is no longer retained) and returns the decision,
trace, and `version` (omitting `app` when no app document was read; `version` can be fed directly back as `at`). See
[Checks in code](../integration/checks.md) for response fields and locating requests.

## Changes

A change applies entry operations against a `base` revision of one document:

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

| Operation | Fields | Effect |
|---|---|---|
| `putPolicy` | `policy`, optional `ifMatch` | Add or replace policy by id. |
| `removePolicy` | `id`, optional `ifMatch` | Remove policy. |
| `putBinding` | `binding`, optional `ifMatch` | Add or replace binding by id. |
| `removeBinding` | `id`, optional `ifMatch` | Remove binding. |
| `putRole` | `role`, optional `ifMatch` | Add or replace role whole (app and tenant documents). |
| `removeRole` | `id`, optional `ifMatch` | Remove role. |
| `putRateLimit` | `rateLimit`, optional `ifMatch` | Add or replace rate limit rule in place. |
| `removeRateLimit` | `id`, optional `ifMatch` | Remove rate limit rule. |
| `putCatalog` | `catalog` | Set app catalog; omit `catalog` to remove it. |
| `setLimits` | `limits` (all 6 condition limits as positive ints, plus optional [entry budgets](./language.md#entry-budgets)) | Replace platform `limits` whole (omitted budgets reset to defaults; omit `limits` to reset all). Non-integer values return `400`. |
| `setAttributes` | `attributes` (array) | Set platform external attributes; omit `attributes` to clear. Non-array returns `400`. |

**Request size & work-budget guards**:
- Changes carry at most `maxChangeOperations` (20,000 default) operations, and document-carrying routes accept bodies up
  to 10 MB (larger bodies return `400` before checking operations). Non-document routes (`simulate`, `explain`, `analyze`,
  lifecycle steps, `:rollback`, break-glass) cap request bodies at 64 KB (`400` before parsing).
- Before parsing a document body (or decoding an uncached large document), the control host acquires weight from its
  work budget charged to the caller's tenant (after tenant isolation when the path names the document). If contended, a
  call waits up to half the pipeline timeout before returning `503` with `Retry-After: 1`. Each tenant uses at most half
  the budget while another waits, while a single oversized call caps at the full budget so it can always proceed alone.

**Optimistic concurrency & whole-document apply**:
- `ifMatch` is the SHA-256 of the entry as stored; mismatch returns `412`. A stale `base` returns `409 BASE_MOVED`.
- `POST /documents/{key}:apply` (`{"document", "mode", "note"}`) computes operations from a whole document:
  - `MERGE` adds and updates entries without deleting omitted ones; each section retaining omitted entries emits an
    `OPERATION` `WARNING` naming the kept ids.
  - `REPLACE` also removes omitted entries and checks the file's header `revision` against current head (returning `409`
    if head moved, except for unpublished documents).
- Set a tenant's `boundary` or platform `boundaries.default` with `:apply`. Tenant principals cannot remove or change a
  platform-assigned boundary (`403`).
- A DENY with `onMissing: "nomatch"` requires a matching entry in `confirmations`
  (`{"policy", "statement", "digest", "kind": "deny-nomatch"}`) before publish.

```mermaid
flowchart LR
    D[DRAFT] -->|checks pass| C[CHECKED]
    C -->|shadow| S[SHADOWING]
    S -->|window closes| R[READY]
    C -->|skip-shadow| R
    S -->|window closes,<br>needs approval| A[AWAITING_APPROVAL]
    C -->|skip-shadow,<br>needs approval| A
    A -->|approve| R
    R -->|publish| P[PUBLISHED]
    S -->|base moved| X[CONFLICTED]
    A -->|base moved| X
    R -->|base moved| X
    X -->|rebase| D
```

**Lifecycle & expiration**:
- Each document allows at most one staged change (`SHADOWING`, `AWAITING_APPROVAL`, or `READY`); staging another returns
  `409 SLOT_HELD`. If writing a candidate fails or is cancelled while claiming the slot, the slot is released and the
  change returns to `CHECKED`; if a `SHADOWING` change's candidate is missing a minute after start, maintenance frees
  the slot, records a `FAILED` change event, and returns the change to `CHECKED`.
- Unfinished changes expire `cosec.control.changes.expire-after` (default 7 days) after proposal (marked `EXPIRED` on
  next read; maintenance scans open changes hourly and `SHADOWING` changes every 1/15 of `shadow.min-duration`, 1 minute
  at default).
- The author can `:rebase` a `CONFLICTED`, `DRAFT`, or `CHECKED` change onto current head (re-runs all checks and drops
  prior approvals and shadow evidence).
- The author or a `cosec:publish` holder can `:abandon` a change (except boundary changes: platform principals only; and
  active break-glass revokes: author only). Every abandon records an `ABANDONED` event naming the author; abandoning a
  break-glass change requires a `REQUIRED` change listener (`503` without one).

### What a change answers {#what-a-change-answers}

Every change-returning route (`POST /changes`, `GET /changes/{id}`, lifecycle steps, `:apply`, `:rollback`, and
break-glass request/approval) returns the same contract (`contract/control/change.json`):

- **Always present**: `id`, `key`, `base` (`revision`, optional `digest`), `operations`, `author` (`tenant`,
  `principal`), `note`, `kind`, `state`, `findings`, `createdAt`, `updatedAt`.
- **Optional (present once populated)**: `candidate` (digest reviewed for approval), `skipShadow` (reason),
  `publishedRevision`, `escalations`, `approval` (`approver`, `at`, `candidate`, `covers`, optional `kind`: `PERSON` or
  `WORKLOAD`), `shadow` (`window`, `startedAt`, optional `closed` with `closedAt`/`blocked`/`insufficient`/`counts`/optional
  `vanished`; while open, `GET /changes/{id}` adds `acknowledged` and `waitingFor` with up to 20 sorted `instances` and
  `more`), `confirmations`, and `origin`.
- **Never exposed**: internal store bookkeeping (`checkedWith` heads, reporting instance sets, approver rights snapshot).

`escalations` is bounded (`contract/control/escalations.json`): grant-analysis items group by policy statement and
reason (at most 200 groups, each with up to 3 examples clipped to 256 characters, plus one `TOO_LARGE` summary for the
rest); non-grant items report one entry per affected document entry, document, or boundary.

`origin` records how the author was identified on request-created changes (omitted from `GET /changes` summaries):
- **Every reader** sees `asserted` (`true` when accepted via `CoSec-Identity` rather than direct credential
  verification) and `via.method` (`jwt`, `api-key`, `service`, or `in-process`).
- **Readers permitted `cosec:approve` on the change's document or `cosec:read` on `platform`** also see `via.credential`
  (id only, never secret), `via.request`, and `peer` (connection address).
- **All other readers** (including the author, and anyone whose authorization is Indeterminate) do not receive those
  three fields at all.

Exact schemas and closed value sets (`state`, `kind`, `severity`, `escalationReason`, `shadowOutcome`, `decision`,
`cause`, `reason`, `effect`, `outcome`, `conflict`, `approverKind`) live in
[`contract/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract/control) and are verified by contract tests.

### Listing documents {#listing-documents}

`GET /documents?kind=tenant` (or `kind=app`) returns `{"documents": [{"key": "tenant:acme"}, ...], "next": "...", "asOf": "..."}`
sorted by key (`limit` 1–200, default 20; `after` = previous `next`). It reads the store's document index (not the
documents themselves, so an incomplete first publish can appear and still `404` on `GET`), refreshed at most every 5
seconds per control host (`asOf` reports the refresh timestamp). Tenant principals seeing only their own document check
its index directly without reading the full list.

Authorization:
- **Full list**: `cosec:read` on the layer (`doc/tenant` or `doc/app`). Layer read reveals only existence, not contents
  (`cosec:platform-admin` and `doc/tenant/**` include it; grant listing-only to a service principal with `cosec:read` on
  `doc/tenant` in `cosec-control`).
- **Own document only**: tenant principal requesting `kind=tenant` with `cosec:read` on its tenant document.
- **Everyone else**: `403` without detail.

Invalid `kind` returns `400`; store errors return `503`. Also exposed on the service port and via
[`ControlService.documents`](../integration/checks.md#changing-policies-from-your-code).

### Finding open changes {#finding-open-changes}

`GET /changes` lists open changes filtered by `document=<key>`, non-final `state=<STATE>` (`DRAFT`, `CHECKED`,
`SHADOWING`, `AWAITING_APPROVAL`, `READY`, `CONFLICTED`), or both (at least one required; `limit` 1–200, default 50;
`after` = previous `next`):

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

Each summary (`contract/control/change-summary.json`) mirrors the matching fields of `GET /changes/{id}` (undecodable
records appear with `id`, `key`, and `state: "UNREADABLE"`). Only changes visible via `GET /changes/{id}` (authored by
the caller or on a document the caller can `cosec:read`, within tenant isolation) are returned.

State-filtered listings check authorization before reading: tenant principals scan their own tenant; platform principals
scan layers where they hold `cosec:read` (`doc/tenant`, `doc/app`, `doc/platform`); all others get `403` without detail.
Each request scans at most four pages of underlying entries, so an empty or short page with a non-null `next` is not the
end — continue until `next` is `null`. Because a `state` cursor encodes the scan position (`document` and `id`) in
base64url without encryption, a tenant principal without `cosec:read` can decode `next` to observe open-change counts
and ids for its own tenant (direct `GET /changes/{id}` still returns `404`). Document-filtered listings read only that
document's open changes.

### Listing cursors {#listing-cursors}

`next` is a stateless, non-expiring, URL-safe (`A-Z a-z 0-9 - _`) base64url token valid on any control host; pass it
back unchanged as `after` (`contract/control/cursor.json`). Treat its contents as non-contractual (it is encoded, not
encrypted). Malformed tokens or tokens from another listing or `kind` return `400`.

Open changes are tracked in dedicated Redis sets ([Storage](../operations/storage.md#redis-keys)). If a store's
open-change index has not been initialized, `GET /changes` answers `503` until `cosec-migrate repair-references` repairs
it.

## Trying changes in shadow mode

`POST /changes/{id}:shadow` stages a `CHECKED` change and opens a shadow window. Data-plane instances (with
`cosec-cocache` and `cosec.authorization.shadow.*`, enabled by default at 10 % sampling) re-evaluate sampled requests
against the candidate without affecting live decisions. A candidate is compared only on requests that read its document
and only by instances running its base revision. Tenant candidates evaluate against the app document set they would
trigger once published (including read/compile failures of added or removed app documents); an unreadable base document
reports `BASE_MISMATCH`.

| Outcome | Meaning |
|---|---|
| `SAME` | Same decision by the same statement. |
| `BY_CHANGED` | Same decision by a different statement. |
| `OBLIGATIONS_CHANGED` | Same Permit and statement, different matching rate limit rules. |
| `BECAME_DENIED` | Live could not decide; candidate denies. |
| `WIDENED` | Candidate permits where live did not. |
| `NARROWED` | Live permitted; candidate does not. |
| `BECAME_INDETERMINATE` | Candidate is Indeterminate where live was not (other than missing external attribute). |
| `CANDIDATE_INDETERMINATE` | Candidate reads an external attribute not fetched for the live request (shadow fetches none). |
| `CANDIDATE_ERROR` | Instance failed to compile/evaluate the candidate or read an app document the candidate introduced. |
| `BASE_MISMATCH` | Instance has a different base revision installed (not counted as a sample). |

**Window closing rules**:
- **Blocked (immediate)**: any instance reports `CANDIDATE_ERROR` — the change can never publish; abandon it.
- **Passed**: `cosec.control.shadow.min-duration` (15 min) elapsed, at least `cosec.control.shadow.min-samples` (1,000)
  non-`BASE_MISMATCH` samples collected, and every live shadowing instance has acknowledged the window.
- **Insufficient**: `cosec.control.shadow.max-duration` (24 h) reached without meeting the sample, acknowledgement, or
  vanished-instance requirements.

**Live instance acknowledgements & vanished reporters**:
- Each instance compiles every newly staged candidate off the request path (at most one report interval of compile work
  per cycle, oldest staged first) even if it sees no traffic for that document, and acknowledges it in its periodic
  status (every 10 s by default). An instance whose `AttributeProvider` set disagrees with the control host reports
  `CANDIDATE_ERROR` immediately, blocking the window before publish.
- A **live** instance is one whose status was written in the last minute (instances with shadowing disabled or a custom
  `CandidateSource` mark themselves non-shadowing and are not waited for; an undecodable status remains live until its
  1-minute window expires and blocks passing). Missing acknowledgements log
  `Shadow window <w> of change <c> is waiting for the acknowledgement of [<instances>]` and appear in
  `shadow.waitingFor` (`The staged list cannot be read` and rising `cosec.shadow.staged.age` indicate a read problem;
  [Observability](../operations/observability.md#metrics)).
- Once an instance reports on a window, it must keep reporting until close; if its report disappears, the window logs
  `Shadow window <w> of change <c> is waiting for [<instances>]` and closes *insufficient* at `max-duration` with those
  instances listed in `vanished`.
- Control maintenance inspects open windows every 1/15 of `shadow.min-duration` (1 min default, one control instance at
  a time, oldest-checked first; truncated passes log `looked at <k> of <n> windows`; undecodable shadowing records warn
  at most hourly). On close, the change moves to `READY`, `AWAITING_APPROVAL`, or `CONFLICTED` (if head moved).
- Each instance flushes a final report when its candidate is withdrawn (reports expire 8 days later); withdrawing a
  candidate never removes a different change that later took the slot. Rate-limit-only changes produce no decision diffs.

**Skipping shadow**: `POST /changes/{id}:skip-shadow` with a `reason` requires `cosec:skip-shadow` (`cosec:tenant-admin`
holds it on its own tenant only), records `skipShadow`, and moves straight to `READY` or `AWAITING_APPROVAL` (skipping
never bypasses approval or protects against host provider mismatches). Break-glass changes have no shadow window.

### Taking a busy slot

While a staged change holds a document's slot, normal proposals wait (`409`). Two emergency changes preempt the slot:

- **Active break-glass revokes**: always preempt for an unexpired break-glass binding. Only another active break-glass
  revoke can preempt an active revoke, and only its author can abandon it. Expired break-glass revokes wait like normal
  changes. If a revoke stalls at `READY` (e.g. `REQUIRED` listener store outage), re-issuing the revoke or calling
  `POST /changes/{id}:publish` completes it (a revoker who cannot read the stalled change preempts with a new revoke);
  concurrent revokes auto-retry up to 3 times on `CONFLICTED` while the binding still grants.
  `DELETE /break-glass/{bindingId}` returns `200` only after the binding stops granting, `404` if absent (or already
  removed), and `409` for non-break-glass bindings or unresolved conflict states (no change is proposed for `404` or
  ordinary bindings). While a `REQUIRED` change listener store is down, revoke the principal's tokens via
  `TokenRevoker.revokeSubject` instead.
- **Strictly narrowing changes** staged/skipped by a `cosec:skip-shadow` holder: every operation must remove a binding
  to an ALLOW-only policy, make an attachable ALLOW-only policy non-attachable with identical statements, or add a
  DENY-only policy or binding to one. Anything that removes/un-attaches a DENY, replaces an existing entry, or touches a
  policy id shared by tenant and platform waits normally.

(Blacklist blocks are read at request time and never touch documents or slots;
[Blacklist](../guide/security-model.md#blacklist).)

The preempted holder is marked `CONFLICTED`, its candidate withdrawn, and a `FAILED` event recorded (`preempted by <change>`);
if marking fails, the preemption returns `503` (or records `conflicted by <change>, which did not take the slot`). A
`READY` holder whose revision is already on the chain is settled `PUBLISHED` first, freeing the slot. Publishing checks
slot ownership before `PUBLISHING` and again before writing head (`another change took the staging slot before the head
write` / `the document moved before the head write`); a narrow race across the final store write leaves the preemptor to
conflict cleanly on the moved base.

## Approval

No principal can grant beyond its own rights. On check, grant analysis compares every new or widened grant against the
author's effective rights and emits an *escalation* for anything it cannot prove contained:

| Reason | Meaning |
|---|---|
| `NOT_COVERED` | No single ALLOW held by the author is proven to contain the grant. |
| `DENY_OVERLAP` | A DENY binding the author may overlap the grant. |
| `CROSS_TENANT` | Author is not in the document's tenant. |
| `UNRESOLVED` | New or changed binding targets a policy no document defines. |
| `ANONYMOUS` | Grant to `Anyone` in default tenant `(0)` (reaches unauthenticated callers). |
| `UNREADABLE` | An affected app document cannot be read, or the app list is incomplete for an all-apps grant ([Storage](../operations/storage.md#publishing-through-the-control-plane)). |
| `TOO_LARGE` | Analysis hit its comparison budget (4,000,000 comparisons), the 80,000-fragment cap, or the 200-statement grouping cap (below). Split the change; unchanged policies/statements cost almost nothing. |
| `NOT_ANALYZED` | Non-trust-root change that writes to `platform` or `app:*`, removes a DENY there (one per affected policy or binding), or modifies a tenant `boundary`. |
| `TENANT_BINDINGS` | Informational accompaniment to `NOT_ANALYZED` on an app document: upper-bound count (and first 20 names) of tenant documents binding a widened permission policy (`tenants binding [<policy>] in app <app>`). Never replaces `NOT_ANALYZED` and never invalidates an existing approval by itself. |
| `BREAK_GLASS` | New or changed break-glass binding (always requires a second person). |
| `DETECTION_TIMED_OUT` | Emitted only in post-publish `REVIEW_NEEDED` events when re-analysis timed out. |
| `ROLE_CLASS` | Informational record placed when the [role class](#the-role-class) lifts `CROSS_TENANT`/`NOT_COVERED`/`DENY_OVERLAP`; needs no approval. |
| `UNKNOWN` | Unrecognized reason read from a record written by a newer release (never informational). |

**Grouping & bounds**: grant-analysis escalations group by `(policy statement, reason)`. Each `subject` embeds the
statement (`<policy>[<index>]` or `<policy> (does not resolve)`), reason, fragment count, and SHA-256 of the fragments;
`detail` shows the first 3 examples clipped to 256 characters. Statements past 200 collapse into one `TOO_LARGE` entry
with its own count and digest. Because approvals bind to the exact `subject` list, any added/removed/changed fragment
requires re-approval.

**How author rights are evaluated**:
- Reflects the request's credential: role-capped API keys ignore named principal ALLOWs and attachments while keeping
  their DENYs; break-glass bindings never count toward granting rights.
- Token `attributes` of any JSON type stringify (`true`, `3`) just as on the data plane.
- Expiring bindings (`expiresAt`) only cover grants expiring no later (otherwise escalated with shortfall `EXPIRY`;
  making a policy attachable also escalates).
- Policy ids defined in both tenant and platform are treated conservatively as ambiguous (granting nothing and acting as
  an all-encompassing DENY for the author).
- Every app document in the app list is read for author DENYs (unreadable apps yield `UNREADABLE`; before
  `cosec-migrate repair-references` completes the app list, any `app: "*"` binding or attachment yields `UNREADABLE`).
- Deleting a tenant policy that shares a platform policy id is analyzed as granting the platform policy to existing
  tenant bindings/attachments.
- Tenants can remove their own DENYs unilaterally; removing a DENY (including via `removeRole` or shrinking `putRole`)
  in `platform` or `app:*` escalates as `NOT_ANALYZED` (break-glass revokes excepted).

**Trust root & workload rules**:
- A `(platform)` principal holding `cosec:approve` on the document is the **trust root** (its changes skip analysis
  unless `cosec.control.approval.four-eyes=true`, in which case another platform principal must approve). A tenant
  principal holding `cosec:approve` on its tenant approves others' changes while its own are analyzed. Only platform
  principals may set, approve, reject, or abandon tenant `boundary` changes.
- **Workloads are never trust root and can never approve** (`403`): any credential whose `kind` is not `person` (API
  keys, `ControlCaller.service`, custom workload authenticators) is treated as a workload regardless of `method`
  ([Authenticators](../architecture/extending.md#authenticators)).
- **Limitations of analysis**: a platform-written DENY inside a tenant document is advisory (tenant admins can delete
  it — enforce hard limits via platform `boundary` or platform/app documents); an `Anyone` DENY with `subject.id` limits
  execution, not granting (bind personal DENYs to the principal); with four-eyes off, the trust root bypasses analysis.

**Approving & rejecting**:
- Another person holding `cosec:approve` calls `POST /changes/{id}:approve` with the reviewed `candidate` digest (mismatch
  returns `409`; authors cannot self-approve; `:reject` with `reason` ends the change).
- Approvals require a `PERSON` credential with an id (`403` otherwise), are valid for
  `cosec.control.approval.expire-after` (72 hours) for that candidate only, and record the approver's credential `id`
  (`jti`), `issuedAt` (`iat`), and `kind` (`PERSON`/`WORKLOAD`).
- At publish, only an approval recorded with `kind = PERSON` and a credential id counts (missing-kind approvals fail
  with `APPROVAL`: `the approval does not say its approver was a person: approve the change again`). If the approver's
  token or subject is revoked before publish, the approval is invalidated (a credential without `issuedAt` is
  invalidated by any subject revocation; once an access token expires, use `TokenRevoker.revokeSubject`). Revocation
  reads fail closed with `503` here (keeping the approval until the store recovers); `cosec.jwt.token-validity.refresh`
  must be at least `cosec.control.approval.expire-after` or startup fails.
- For `MembershipProvider` approvers, publish checks both the intersection of approval-time and current roles and all
  current memberships so a newly attached role DENY invalidates the approval.
- Break-glass approvals are written to a `REQUIRED` change listener before persisting. `GET /changes/{id}` exposes only
  who/when/what was approved — never the approver's credential, memberships, or attributes.

### The role class {#the-role-class}

To let an external IAM or role-sync service write tenant roles without human approval per write, grant it
`cosec:manage-roles` on the tenant document:

- **Scope**: applies strictly to tenant-document changes consisting exclusively of `putRole` and `removeRole`
  operations. Any other operation, or any platform/app document, triggers full normal analysis.
- **Control-plane exclusion**: never covers roles of `cosec.control.app-id` (neither written nor replaced nor removed)
  or roles without an app; governance roles always require human approval.
- **Lifted reasons**: lifts only `CROSS_TENANT`, `NOT_COVERED`, and `DENY_OVERLAP`, recording one informational
  `ROLE_CLASS` escalation in their place. Uncertainty escalations (`UNREADABLE`, `UNRESOLVED`, `TOO_LARGE`, etc.) still
  require human approval.
- **Full enforcement & re-check**: `cosec:write`, `cosec:grant`, and `:publish` re-analysis still run normally —
  revoking `cosec:manage-roles` before publish returns the change to `AWAITING_APPROVAL`.

Security is bounded by the format itself: tenant roles derive only bindings for that tenant's members to app-defined
`perm:` policies already approved in the app document (never `"*"`), tenant isolation confines members to their tenant,
and the tenant's [boundary](./language.md#boundaries) caps every permit.

## Publishing and rolling back

`POST /changes/{id}:publish` publishes a `READY` change. Always inspect the returned `state` — the endpoint returns
`200` even when re-checks transition the change to `CONFLICTED`, `DRAFT`, or `AWAITING_APPROVAL` (only `PUBLISHED`
means published).

If the shadow window observed `WIDENED`, `NARROWED`, `BECAME_INDETERMINATE`, `BECAME_DENIED`, or `OBLIGATIONS_CHANGED`
outcomes, or closed as insufficient, the request body must acknowledge the exact non-zero counts or receive `428`:

```json
{ "ack": { "window": "<window id>", "counts": { "SAME": 4180, "NARROWED": 3 } } }
```

**Self-lockout check (`V4`)**: changes to `platform`, `tenant:(platform)`, or the control app's document are evaluated
against the operator's in-flight request and `cosec:publish` on that document. A lockout emits a `V4` `WARNING` on
proposal and blocks `:publish` with `422` unless `"lockout": true` is passed (recorded with the acknowledger). The
deciding statement is named only if the operator can read its defining document. Limitations: checks only the
publisher's current request (not other operators, future expirations, time windows, IP changes, or `ext.*` attributes,
and not tenant documents). Recover from an actual lockout with
[`cosec-migrate restore`](../operations/storage.md#recovering-from-a-lock-out).

**Publish re-checks & settlement**:
- Re-validates the publisher's entry rights, grant analysis, and approval (valid, unexpired, matching candidate, neither
  author nor publisher, approver still holds `cosec:approve` under their recorded credential constraints). Failing
  approval returns to `AWAITING_APPROVAL`; head/slot movement moves to `CONFLICTED`; compile failure moves to `DRAFT`.
- Idempotent recovery: if head was written but settlement failed (`503`, never `409`), retrying `:publish` (even on an
  already-`PUBLISHED` or previously `EXPIRED` change whose revision is on the chain) finishes settlement and releases
  the slot without writing a new revision; expiry also settles any change whose revision is already in effect as
  `PUBLISHED`.
- Only the target document's head is CAS-checked on write. If another referenced document moved between the final check
  and write, post-publish re-analysis emits `HEADS_MOVED` or `REVIEW_NEEDED` while keeping the revision published
  ([What a publish compares](../operations/storage.md#what-a-publish-compares)).

**Rollback**: `POST /documents/{key}:rollback` with `{"revision": 11, "note": "..."}` proposes a `ROLLBACK` change
restoring that revision through the standard check/shadow/approval/publish flow (including fresh `confirmations` for any
restored `onMissing: "nomatch"` DENY). Revision retention rules are in [Storage](../operations/storage.md).

### Propagation {#propagation}

`GET /documents/{key}/revisions/{revision}/propagation` reports rollout progress from the statuses every `cosec-cocache`
process writes every few seconds (publishing never waits for propagation):

```json
{ "revision": 5, "installed": 3, "holding": 3, "recent": 50, "unknown": 0, "asOf": "2026-11-20T09:00:04Z" }
```

`recent` = instances reporting in the last minute; `holding` = recent instances holding this document at any revision;
`installed` = holding instances at `revision` or newer; `unknown` = recent instances whose separate resident-document
record is missing or undecodable. Rollout is caught up when `installed == holding` and `unknown == 0` (`holding == 0`
means no instance currently caches that tenant document; the next request loads the published revision). Instances
update their resident record before their next status; control hosts cache reads for at most 5 seconds (`asOf`) and
return `503` on read failure (never stale data). Shadow passing reads only small statuses, never resident records.

### The readers of the store {#instances}

`GET /instances` (platform-read authorization; not exposed on the service port) lists every `cosec-cocache` process that
reported within the last hour (`contract/control/instances.json`), enabling safe visibility during rolling upgrades:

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

`live` marks statuses within 1 minute of `asOf`. Instances whose status omits `release` (older hosts) or fails decoding
(`unreadable`) are counted under `releases.unknown`. Control hosts log
`Instances of <n> release(s) read this store in the last hour: ...` when multiple releases are present and change, and
export `cosec.control.instances.releases` ([Observability](../operations/observability.md#metrics)). Cached at most 5
seconds, like `propagation`.

## Access reviews

`POST /analyze` answers who could be permitted or denied an action on a resource in a tenant:

```json
{ "query": { "tenant": "acme", "app": "order", "space": "team-a", "action": "order:read", "resource": "order/42" } }
```

Returns `allows` and `denies` listing matching bindings across `platform`, the queried tenant, and (when `app` is set)
that app document, with document, subject, app, space, policy, and statement index:

- `conditional` marks statements/policies with conditions or bindings with `expiresAt` (not evaluated).
- `breakGlass` marks platform break-glass bindings (listed with `expiresAt` as `cosec:root` allows in `(platform)`
  reviews).
- Omitting `app` or `space` matches bindings for any app or space.
- Documents the caller cannot `cosec:read` (including the queried tenant) are counted in `hidden`, and bindings pointing
  into them appear in `opaque` (`cosec:analyze` grants querying, not reading hidden bindings). Built-in control-plane
  policies (`cosec:platform-admin`, `cosec:tenant-admin`, `cosec:tenant-viewer`) always expand to their statements rather
  than `opaque` (tenant built-ins are marked `conditional`).
- Attachments are excluded (membership-dependent). Bindings filter by tenant exactly as the engine does (e.g. a platform
  binding to `principal:globex/bob` never appears in `acme`).

## Policies in CI

Validate documents against the [JSON Schemas](./language.md#json-schema), then compile them with `cosec-document`:

```kotlin
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.PolicyDocumentCompiler
import java.io.File

val platform = PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", File("platform.json").readBytes())
val acme = PolicyDocumentCodec.decode(DocumentKind.TENANT, "acme", File("tenant-acme.json").readBytes())
// Platform limits and declared attributes, matching the control plane.
val compiler = PolicyDocumentCompiler.forPlatform(platform)
compiler.validate(platform)
compiler.validate(acme)
compiler.checkReferences(acme, platform)
```

`decode` throws `SnapshotFormatException` and `validate` throws `DocumentCompileException` with every error and JSON
path.

### Testing decisions

`cosec-testkit` runs scenario assertions against the real authorization engine in JUnit tests:

```kotlin
dependencies {
    testImplementation("me.ahoo.cosec:cosec-testkit")
}
```

Organize documents in `cosec-migrate convert` layout alongside one JSON file per scenario:

```text
src/test/resources/policies/
  documents/
    platform.json
    apps/order.json
    tenants/acme.json             ids URL-encoded: tenants/%280%29.json for (0), tenants/acme+west.json for "acme west"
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

Example scenarios:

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

Strict fail-fast guards: `load` fails on compile errors, a missing `platform.json`, unexpected files/directories beside
`platform.json`/`apps/`/`tenants/`/`report.json`, non-`.json` files under `apps/` or `tenants/`, shortened filenames
without `report.json`, or scenarios targeting a tenant/app missing from a non-empty `tenants/`/`apps/` directory unless
explicitly declared via `withoutDocument` (default tenant `(0)` may be absent). `tests` fails if no `.json` scenarios
exist. Also available: `check(file)`, `check(name, json)`, `evaluate(json)` (whose `describe()` matches `expect`
syntax), and `PolicyTestKit.of(platform, apps, tenants)` from JSON strings.

| Scenario field | Meaning |
|---|---|
| `description` | Free text. |
| `credential` | Required: `tenant` + `id` (both required), optional `roles`, `policies`, `attributes`; or `{"anonymous": true}`. |
| `membershipProvider` | Merged with `credential` as in the pipeline: `roles` by space (`{"": ["reader"]}`) and `attachments`, or `{"fails": "message"}`. |
| `request` | Required: `action`, `resource` (`type`, `id`; `attributes` is rejected), optional `space`, `hostApp`, `time` (ISO instant), `ip`, `device`, `blocked`, `headers`, `attributes` (`request.attributes.*`). |
| `withoutDocument` | `["tenant"]`, `["app"]`, or both when intentionally testing a tenant/app without a document file. |
| `expect` | Required `decision` (`Permit`, `Deny`, `Indeterminate`, `Rejected`, or `InvalidRequest`), plus optional `by` (`null` for implicit deny), `cause`, `reason`, or `refused` (`action`, `resource`, or `header`). Only specified fields are compared; unknown fields fail. |

`http.origin.host` and `http.referer.host` derive from `headers` (ASCII-lowercased), `http:HEAD` evaluates as
`http:GET`, HTTP paths normalize, and pipeline `400` cases (lowercase HTTP method, dot segments, conflicting duplicate
read headers) yield `InvalidRequest`. Rate limits and route maps do not run; only `ext.*` declared in `platform.json`
compile (evaluated as unavailable via `onMissing` — use [`simulate`](#simulating-a-request) to test against control-host
providers). No Jackson types appear in the kit's public API.

### Testing your code against a real pipeline

`PipelineFixture` (`@ExperimentalCoSecApi`, like `PolicyTestKit`) wires a real `Pipeline` over your documents for testing
HTTP status codes, problem bodies, `SecurityContext`, route maps, rate limits, and custom `DecisionListener`s:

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
            // Handler context for the permitted request; follow-up checks run through the same pipeline.
            val context = fixture.securityContext(request)
            check(AuthorizationChecker(fixture.pipeline).check(context, "http:DELETE", "/orders/1").not())
        }
    }
}
```

Use `runBlocking<Unit>` so JUnit never silently skips a test method that returns a non-`Unit` assertion result.

Key capabilities:
- **Construction**: `PipelineFixture.load(dir)` or `PipelineFixture.of(platform, apps, tenants, routes, listeners, rateLimiter, authenticator)`
  (fails fast on compile errors; close the fixture when done). Passing a custom `authenticator` keeps your own
  credentials (disabling `fixture.authorization(...)` and `fixture.request(..., principal)`).
- **`PipelineFixture.Principal(id, tenant, roles, policies, app, attributes)`**: simulates an authenticated token
  (default tenant `(0)`, `role`/`role@space`, attachments, credential app, `subject.attributes.*`; not an API key, so no
  role cap or break-glass exclusion). Omit for anonymous requests.
- **Route maps, rate limits, listeners, lifecycle**: pass `RouteMapCodec.load(...)` for business actions,
  `LocalRateLimiter(clock = { now })` to advance windows (defaults to an internal `LocalRateLimiter`), and custom
  `DecisionListener`s (`REQUIRED` runs before `evaluate` returns; `BEST_EFFORT` flushes on close). Call `end(context)`
  to simulate post-response context teardown ([Checks in code](../integration/checks.md#how-a-check-relates-to-the-request-pipeline)).
- **Failure testing**: `PipelineFixture.unreadable(routes, listeners)` simulates an unreadable store (`503 unavailable`
  on every request) to verify fail-closed behavior.
- **Gateway headers (`IdentityHeader`)**: generates forwarded `CoSec-Identity` headers for `cosec.pipeline.mode=gateway`
  tests — `forSubject(...)` for a person token, `forWorkload(...)` for a workload (cannot approve, not trust root, no
  break-glass). **Generate a fresh header per request** because services reject headers older than
  `cosec.pipeline.identity.max-age` (`60s`) + `cosec.authentication.revocation.skew` (`5s`) with `401 token-expired`
  regardless of `validFor` (pass a `clock` to test expiry;
  [Services behind the gateway](../integration/web.md#services-behind-the-gateway)).
- **Real tokens**: `PermittedRequest.withToken(token, verifier, revocations)` requires an explicit `RevocationReader`
  (pass `RevocationReader.NONE` when testing non-revoked tokens; invalid, expired, or revoked tokens throw
  `IllegalArgumentException`).

### Testing your application {#testing-your-application}

Code that reads `SecurityContext` requires a pipeline-minted context (hand-built or mocked contexts are rejected so
tests never silently fall back to anonymous). `PermittedRequest`, `IdentityHeader`, and `CoSecTestBindings` are stable
APIs requiring no opt-in:

| Factory | Use for | Context contents |
|---|---|---|
| `PermittedRequest.forSubject(subject, tenant, app, space, roles)` | Signed-in caller in `enforce` mode | Same as `PipelineFixture.securityContext`: `subject.method` = `testkit`, no session, `forwardedIdentity` = `null` |
| `PermittedRequest.withIdentity(header)` | Service in `gateway` mode with an `IdentityHeader` | Gateway-decoded context with `forwardedIdentity` populated |
| `PermittedRequest.withToken(token, verifier, revocations)` | Code needing a real token session (e.g. tenant switch) | Context produced by `TokenAuthenticator` |

`CoSecTestBindings` (`me.ahoo.cosec.testkit.webflux` or `me.ahoo.cosec.testkit.webmvc`, requiring the matching web
adapter on the test classpath) binds contexts in tests and refuses hand-made or ended contexts:

```kotlin
dependencies {
    testImplementation(platform("me.ahoo.cosec:cosec-bom:<version>"))   // or your existing BOM
    testImplementation("me.ahoo.cosec:cosec-testkit")
}
// without BOM: testImplementation("me.ahoo.cosec:cosec-testkit:<version>")
```

**Handlers behind CoSec's filter** (backed by `TestingYourWebFluxApplicationTest` and `TestingYourWebMvcApplicationTest`):

```kotlin
@file:OptIn(ExperimentalCoSecApi::class)   // only for PipelineFixture and Pipeline.behindGateway

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.testkit.IdentityHeader
import me.ahoo.cosec.testkit.PermittedRequest
import me.ahoo.cosec.testkit.PipelineFixture
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings   // me.ahoo.cosec.testkit.webmvc.CoSecTestBindings on Spring MVC

// WebFlux: kit documents and principals behind the real filter
PipelineFixture.of(tenants = mapOf("acme" to documents)).use { fixture ->
    val client = WebTestClient.bindToRouterFunction(routes)
        .webFilter<WebTestClient.RouterFunctionSpec>(CoSecTestBindings.filter(fixture.pipeline))
        .build()
    val alice = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))
    client.get().uri("/orders/1").header("Authorization", fixture.authorization(alice)).exchange()
        .expectStatus().isOk
    client.get().uri("/orders/1").exchange().expectStatus().isUnauthorized
}

// Spring MVC behind a gateway: identity gate + forwarded header
val mvc = MockMvcBuilders.standaloneSetup(Orders())
    .addFilters<StandaloneMockMvcBuilder>(CoSecTestBindings.filter(Pipeline.behindGateway()))
    .setCustomArgumentResolvers(SecurityContextArgumentResolver())
    .build()
mvc.get("/orders/1") { header(IdentityHeader.NAME, IdentityHeader.forSubject("alice", "acme")) }
    .andExpect { status { isOk() } }
```

**Spring Boot tests in `gateway` mode**: auto-configuration refuses to start without
`cosec.pipeline.identity.only-gateway-can-reach=true`. In tests, supply `IdentityHeader.ONLY_GATEWAY_CAN_REACH` (never
copy this into production config; [Services behind the gateway](../integration/web.md#services-behind-the-gateway)):

```kotlin
@SpringBootTest(properties = [IdentityHeader.ONLY_GATEWAY_CAN_REACH])   // or @TestPropertySource(properties = [...])
class OrdersServiceTest
```

Or when starting the application programmatically:

```kotlin
SpringApplicationBuilder(OrdersApplication::class.java).properties(IdentityHeader.ONLY_GATEWAY_CAN_REACH)
runApplication<OrdersApplication>("--" + IdentityHeader.ONLY_GATEWAY_CAN_REACH)
mapOf(IdentityHeader.ONLY_GATEWAY_CAN_REACH_KEY to "true")
```

**Unit-testing functions that read the caller**:

```kotlin
val alice = PermittedRequest.forSubject("alice", tenant = "acme", roles = setOf("reader"))
// WebFlux: Reactor context or exchange
StepVerifier.create(CoSecTestBindings.withSecurityContext(currentUser(), alice)).expectNext("alice").verifyComplete()
CoSecTestBindings.bind(exchange, alice)
// WebFlux coroutines: attaches to the coroutine's Reactor context so awaited Monos see it
val user = CoSecTestBindings.withSecurityContext(alice) { currentUser().awaitSingle() }
// Spring MVC: CoSecSecurityContextHolder (restored afterwards) or HttpServletRequest
CoSecTestBindings.withSecurityContext(alice) { currentUser() }
CoSecTestBindings.bind(request, alice)
```

**Next:** publish tested policies to the store, in [Storage](../operations/storage.md).
