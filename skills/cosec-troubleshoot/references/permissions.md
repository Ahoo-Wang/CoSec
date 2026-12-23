# Denied or allowed against expectation

## Unexpected 403 or missing allow

- Which action and resource did the request get? With a route map, a mapped request is `service:verb` on
  `type/id`; **`http:*` statements and `http:` rate limit rules never apply to it**. Unmapped requests are
  `http:<METHOD>` on `http:path:<path>`, and `service:verb` statements never apply to them. On a gateway every request is
  `http:`: a permission written only on `service:verb` (an OpenAPI-generated app document) permits nothing there
  (https://cosec.ahoo.me/scenarios/gateway).
- A role that should grant does not: roles are read from the document as expanded bindings (`role:<roleId>@<app>:<permission>`),
  so check, in order: the token's `aud` is the host's app (`scope-rejected` otherwise); the role is in the token as
  `role` or, in a space, `role@space`; a custom role (tenant document) names the request's app and, if it names a `space`,
  the request's; a permission in a group that is not `spaced` applies in the default space only (a role held in a named
  space and a non-spaced permission never meet); the permission is in the catalog with an `action` (an entry without one
  grants nothing); a `role:` binding id collision or more than 50,000 derived bindings fails the document at `$.roles`.
- Is the policy bound in the right document, with the right app and space? `space: ""` is the default space only;
  roles count only in the request's space (`role@space` claims; unsuffixed roles in the default space).
- Is the binding expired (`expiresAt`)? Is the tenant held by a boundary that does not cover the request?
- Conditions: literals keep their JSON type (`true` vs `"true"`). `http.header.<name>`, `http.origin`, `http.referer`
  and `request.attributes.<name>` come from the request; `http.origin.host` and `http.referer.host` are lower case and
  absent when the value is not a URI with a host. The gateway's route id is `request.attributes.cosec.audit.routeId`.
- `scope-rejected`: the credential's app, or the client's `CoSec-Space-Id` (see the status table in
  [SKILL.md](../SKILL.md)).
- An API key that is valid but holds fewer roles than expected: its `roles` cap keeps only the principal's roles it
  names, exactly by space; attached policies and principal bindings grant it nothing, but their DENYs still apply
  (IDN-2, BND-9), so a capped key is denied what its principal is denied. A key grants nothing its principal does not
  hold (IDN-1), and no API key ever gets break-glass (BRK-8). `roles: []` leaves only `Anyone`, less those DENYs.
- Break-glass that does not apply: only a token CoSec's own `JwtTokenVerifier` verified, and read as a person's, gets it
  (BRK-8, IDN-46), never a token of a custom `TokenVerifier`, even through `TokenAuthenticator`. A session begun on an
  earlier 8.0 preview has no `cosec.kind` claim, reads as a workload's (no break-glass, no approving: `a workload's
  credential ... cannot approve`) and stays so through refreshes, as does one refreshed or switched on a beta.8 replica
  of the issuer (a rolling upgrade or a rollback of it): sign in again on an upgraded issuer. An authenticator naming its method `jwt` makes every
  request `503` (`The authentication method [jwt] is CoSec's own token's`): that name is reserved.

## Request allowed unexpectedly

- Find the deciding statement in the audit event or with `explain`. Any matching DENY would have won, so the expected
  DENY did not match: check its action namespace (`http:*` vs mapped `service:verb`: a platform DENY on `http:*` stops
  covering a path the moment a route map maps it, and a host with a route map logs `... mapped route(s) escape its
  http: statements ...` at WARN for such a document, https://cosec.ahoo.me/scenarios/route-maps), resource pattern, condition
  (an absent attribute makes `eq`/`in`/`prefix`/`cidr` false), binding scope, and `onMissing: nomatch` (lapses
  while its provider fails).
- Is the instance on the expected revision? Compare the audit event's snapshot versions with the published head.
- A break-glass binding permits as `cosec:root` until it expires; audit marks such permits.

## A check in code is false though the documents permit it

- `decide` answers `Deny(null)` before reading any document when the context's request has ended (`PIP-26`: kept
  after the response was written; check within the request, which a streamed body or an async servlet request still
  is), when the pipeline did not make the context (`PIP-27`: the readers return none for a hand-made or mocked one; in
  tests use `PipelineFixture.securityContext` or `PermittedRequest`), or when the action has no `:` or names what
  enforcement refuses (`PIP-15`).
  https://cosec.ahoo.me/operations/troubleshooting#a-check-answers-false
