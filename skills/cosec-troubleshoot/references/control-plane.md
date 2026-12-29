# Control-plane errors

## A call is refused or fails

A first platform document that does not let authenticated callers reach `/cosec/control/v1/**` leaves the control plane
unreachable (403 from the pipeline, before any control check) and `cosec-migrate publish` never overwrites: add the
`control-api` policy of https://cosec.ahoo.me/guide/quick-start to the platform document. Once a platform document
exists, never empty Redis: a later change that closed the control API (every control call 401/403) is undone with
`cosec-migrate restore --to-redis <uri> --document platform --revision <last good>`, which prints the plan, then
`--confirm <head revision>` writes the kept revision as the next one through the control plane's writer
(https://cosec.ahoo.me/operations/storage#recovering-from-a-lock-out). The control plane refuses such a change with 422
(`V4`, `... could not reach the control plane: ...`) unless the publisher sends `"lockout": true`. A control token
is issued for tenant `(platform)` (or the tenant) and app `cosec.control.app-id`; a token for another app is
`scope-rejected` on a host with an app.

Problem bodies of the control API: 401 no authenticated caller; 403 the operator lacks the `cosec:*` action on that
document (bound through `cosec:platform-admin`, `cosec:tenant-admin`, `cosec:tenant-viewer` in app `cosec-control`);
404 no such document, change or route; 409 the change's `base` revision is stale, the document is staged by another
change, or the change is in another state; 410 the revision is no longer kept; 412 an operation's `ifMatch` digest
does not match; 422 the candidate does not compile, refers to a missing policy, or uses a reserved id prefix
(`cosec:`, `g:`, `r:`); 428 a DENY with `onMissing: nomatch` needs a confirmation; 503 the decision or store could not
be read; 500 a stored document or record does not decode (a newer version wrote it during a rolling upgrade: `a stored
value does not decode` at `ERROR`, the exception naming the key), else a defect. A 400's `detail` is one of the control
plane's own checks or names the field that does not parse, never an exception's message; a 400 without `detail` is
logged at `INFO` (`Control API <method> <path> (request <requestId>) is 400: <reason>`). `simulate` and `explain` are
authorized on the tenant that decides the request, `(0)` for one without a `principal` (an anonymous request that
names another tenant is 400), and refuse with 400 a header their documents read sent with different values, as
enforcement does, and an `http` path enforcement refuses (a dot segment, a malformed escape, over 2,048 characters or
256 per segment; path parameters are removed as there) or a typed id over those lengths. Any control request whose
path, query or body holds a string with an unpaired UTF-16 surrogate (a JSON escape such as `"\uD800"`) is 400
before its route reads it (`The request holds a string with an unpaired UTF-16 surrogate`, IDN-10). A 429 on the
control API is the pipeline's: a platform rate limit rule on its paths (per tenant with `key: "scope.tenant"`). A
request without a permitted credential is 401 before any of its body is read. Large bodies on WebFlux need
`spring.codec.max-in-memory-size`; on WebMvc a body over 10MB (the document cap and 2MB) is 400. Without a platform document the control API itself answers 503; publish the
first one with `cosec-migrate publish`. A 401, 403, 404, 500 or 503 carries no `detail`: read why in the control
host's log, `Control API <method> <path> by <tenant>/<principal> is <status> (request <requestId>): <reason>` at
`INFO` from `me.ahoo.cosec.control.api`, matching the problem's `requestId`.

- Control-plane `503` logged `... does not read: ...` naming an id with `/`: a stored record under an invalid id
  fails whole (`SCP-10`); remove that invalid id's Redis keys (`<prefix>:snapshot:*` and `<prefix>:control:*`) after verifying no valid document uses it.

An `:apply` with `REPLACE` answers 409 `REPLACE removes what the file leaves out, and the file was read at revision <m>`
when the file's header `revision` is not the head's: re-read the head, merge, set `revision` to the head's. An `:apply`
with `MERGE` never removes: its `OPERATION` WARNING at `$.policies`/`$.bindings`/`$.roles`/`$.rateLimits` names what
it kept.

When a proposal is `409` with `conflict: OPEN_LIMIT`, the document holds `cosec.control.revisions.max-count` open
changes (`CTL-83`); `heldBy` names the oldest. The author's own oldest failed draft was already abandoned for room:
abandon, publish or let expire the open changes still there.

When `GET /changes/{id}` is `404` for a change that ended, the bound removed it (`CTL-83`): a document keeps its latest
`max-count` ended changes, and reclamation removes older ones past `min-age` whose revision is gone. Read who published
a revision from `GET /documents/{key}/revisions/{revision}` (`provenance`), and the rest from the audit events.

When a control call is `503` with `Retry-After: 1` and `cosec.control.work.refused` counts, it is not the store: the
control plane's work budget (an eighth of the heap) was full of large documents parsed or compiled at once (`CTL-85`).
Retry; if steady, give the host more heap or spread out large `POST /changes` and `:apply` calls.

## A change is refused, or waits for approval

A change refused with `REFERENCES` or `V2` (422) names what it met: `[<id>] is referred to by [<doc>]` for a `<doc>` that
does not refer to it is a publish of `<doc>` that indexed the reference and lost its head write (run `cosec-migrate
repair-references`); `changes between a policy and a boundary` needs `<doc>` moved off it first; `a boundary is not bound`
is a binding of a platform boundary; `an entry's id has no [/]` needs the entry renamed.

A platform change with the `V2` finding `[<id>] is a policy id [tenant:...] already use` adds an id a tenant document
defines or binds; rename the platform policy, or have the tenant remove its own first. A tenant change with the `V2`
finding `[<id>] is a platform policy's id, and this policy is not an exact copy of it` has the id of a platform policy
and different content: a tenant may hold only an exact copy of it (the partition flow), so rename it or make it
identical. While a copy exists the platform's policy cannot be changed (`[<id>] is copied by [tenant:...]`). A
`REVIEW_NEEDED` change event
after a publish means another document the change was checked with moved before the write and the analysis now finds
an escalation nobody approved; the change stays published and needs a person's review.

A platform or app change that only removes entries and waits in `AWAITING_APPROVAL` with `NOT_ANALYZED`
`policy|binding <id> of <doc>` removes a DENY (`CTL-31`): a second platform principal holding `cosec:approve` approves it.

When a tenant change waits for approval with `TOO_LARGE`, the grant analysis spent its four million comparisons
before it reached those grants (`CTL-49`): split the change; what counts is what it adds or rewrites, times what its
author holds. One entry `change of tenant:<t>` means it grants more than 80,000 fragments (actions × resources × bindings
of its granted ALLOWs), and none was analysed: spread the statement's actions or resources, or its bindings, over
several changes.

When every tenant grant over every app (a binding with app `*`, an attachment, also one whose condition narrows it to
apps the change does not name) waits for approval as `UNREADABLE`
after an upgrade, and the control plane logs `The app list is missing or incomplete`, the app list is not complete:
run `cosec-migrate repair-references --to-redis <uri> [--cluster] [--key-prefix <p>]` once, after every control-plane
instance and `cosec-migrate` runs the new version. The same after the list was lost, and after the reclamation pass
logs `The app list misses the app documents [...]; it is incomplete again` (an older instance published an app).

An approval that no longer counts at publish sends the change back to `AWAITING_APPROVAL` with an `APPROVAL` finding:
the approver's token was revoked since, the provider no longer gives the approver its role or now binds it a DENY, a
tenant principal approved a boundary change or (under four-eyes) a platform principal's change, or the approval names
no credential (`the approval does not say what credential its approver approved with`: from before the upgrade, an
older instance, or a credential without an id), so approve again. A 403 on `:approve` with `a workload's credential (an API key, a service) cannot approve`
in the log: approvals are a person's, so approve with a token; a workload's credential (an API key, or a service's own
identity, whose credential is named `service`, IDN-34) is never the trust root either. A change a
service makes through `ControlService` or the service port that waits for a person (`NOT_ANALYZED` on an app's catalog,
`CROSS_TENANT` on a tenant's grant) although it states a platform administrator: no one is the trust root there
(`CTL-81`); give a role projection the role class (`cosec:manage-roles`), or have a person approve on the operators'
routes. A role change of such a service that waits with no `ROLE_CLASS`: the principal lacks `cosec:manage-roles` on
the tenant's document, or the role is of the control plane's own app or has no app, never the class's. A tenant
principal's `SetBoundary`, its `REPLACE` or rollback that would drop the platform's boundary, and its reject or abandon
of a boundary change are 403: a tenant's boundary is the platform's. A 409 on staging means another change holds the
document's slot; only a break-glass revoke of a live binding, or a change that only narrows by a holder of
`cosec:skip-shadow`, takes it, only another revoke of a live binding takes a revoke of a live binding's slot, and a
holder that cannot be marked `CONFLICTED` keeps it (503). A revoke that answered 503 (its REQUIRED listener down) stays
READY in the slot: revoke the binding again once the listener answers, which publishes it. Only its author abandons a
revoke of a live binding (403 for anyone else, the principal it revokes included). `DELETE /break-glass/{bindingId}`
answers 409 `binding [<id>] still grants: change <id> is <state>` when the revoke did not take effect: revoke again if
it is `CONFLICTED`, read its `findings` if it is `DRAFT`. It answers 404 when the platform document has no binding of
that id: check the id; a 404 on a retry means the binding was removed (the revision history says by which revision).
409 `binding [<id>] is not a break-glass binding`: an ordinary binding, live or expired; remove it with a change. 409
`[platform] is at revision <n>, not <m>`: another write, perhaps another revoke of the same binding, moved the platform
document as the revoke was proposed; check whether the binding is still there (retry, or `GET /documents/platform`). A publish retried after its answer was lost reports
`PUBLISHED`, and so does a holder whose answer was lost when another change comes for its slot. A 403 on `:approve`
with `this one names none` in the log: approve with a credential that has an id. A 503 on publish with `the revocations
of the approver could not be read`: the revocation store failed; the change keeps its approval. `FAILED` events with
`another change took the staging slot before the head write`, `the document moved before the head write` (also a
bootstrap, a migration or an older instance, which may have been publishing the same change) or `... was published
over the same base first, by <id>` are publishes that crossed: rebase the change that lost. Blocking a principal is not
a document change: use the blacklist's `BlacklistSource`, which waits for no slot.

## After a publish, and the store

When a change event `HEAD_LOST` arrives, or `cosec.control.revisions.lost` counts, a published revision's head write was
lost in a Redis failover (`CTL-86`): the head is back at the event's base and the change is not in effect. Publish it
again or roll back, and set `min-replicas-to-write` on Redis.

When `cosec.control.revisions.reclaimed-young` counts, or a `WARN` says records younger than `min-age` were reclaimed,
a document's records weighed more than it may retain (`max-count` × the document cap in all, its `max-count` most
recent included, or 26,214 index entries beyond them, `CTL-84`): find the client publishing large documents in a loop and rate-limit it per
tenant. The `max-count` most recent revisions stay, so a rollback to a recent one still works.

When a change or a publish fails with `The back-reference set of [<doc>] policy [<id>] is of the format before
8.0.0-beta.5 (...). Convert the store first`, the control plane logged `The control store was
written before 8.0.0-beta.5` at startup, or `cosecControlStoreFormat` is `DOWN`, the store still holds the
back-references of 8.0.0-beta.4 or earlier, one value per policy, which this version refuses rather than reads as empty
(`CTL-42`). Any other failure of a set, a timeout or a failover, comes through as what it is, without that advice. Stop every control plane of an earlier version and run `cosec-migrate repair-references` once: it converts
them into sets, never replaces a set, and removes the old document list last (`MIG-4`). Data-plane instances are not
affected.

When `GET /changes` answers `503` and the reclaim pass logs `The open-change sets are not kept` at `WARN`, revisions
are not reclaimed: the store still holds the open-change list of 8.0.0-beta.4 or earlier, or an older control plane
wrote it again, and the open-change sets are not trusted until `cosec-migrate repair-references` lists every change of
it and removes it (`CTL-54`). Stop every older control plane and run the command; a `FAILED change [<id>] does not read`
line names a change record to remove or fix before the next run.

## The typed control client does not read a document

- `ControlClient` throws `SnapshotFormatException` (`a <entry> has members this version does not know`): the control
  host is newer than the application's `cosec-control-sdk` and the document holds a member only it knows. The client
  refuses rather than drop it (an `:apply` of what it read would remove the member, `CTL-76`). Upgrade
  `cosec-control-sdk`; meanwhile read the document through `ControlService` as JSON. An unknown closed-set value (a
  state, a conflict) is not this error: it reads as unknown, with its text.
  https://cosec.ahoo.me/operations/troubleshooting#the-typed-control-client-does-not-read-a-document
