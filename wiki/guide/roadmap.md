---
title: "Roadmap"
description: "What CoSec 8.x delivers, where the 8.x line stands today, and what 7.x users should do."
---

# Roadmap

For teams running CoSec 7.x, or evaluating CoSec, who want to know what 8.x delivers and what they can rely on.
Planned 8.x work is tracked in the contributor roadmap,
[`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md) (Chinese), and design decisions are
recorded in the [RFCs](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/rfc). Where this page and an RFC differ, the
RFC is right.

## What 8.0 is

8.0 is a ground-up redesign of CoSec with no backward-compatibility goal: it follows the target architecture, not 7.x
behavior ([RFC 0008](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0008-conformance-and-direct-build.md)).
Correctness is defined by the 8.0 specification and verified by a conformance suite. Key changes:

- **A pure decision engine.** Authorization is a function of the request and an in-memory policy set, with no I/O
  ([RFC 0002](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0002-pure-engine.md)).
- **One flat algorithm over bindings**, with platform and tenant layers, memberships and scopes, replacing the 7.x
  layer order of global policies, principal policies and role permissions
  ([RFC 0004](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0004-unified-model.md)).
- **A typed condition AST, `service:verb` actions and compiled execution**, replacing OGNL, SpEL and custom matchers
  ([RFC 0005](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0005-condition-ast.md)).
- **Policy snapshots** instead of repository reads on every request
  ([RFC 0003](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0003-policy-snapshot.md)).
- **A coroutine pipeline**: `Indeterminate` decisions answer `503`, rate limits run as post-Permit obligations, and
  decision listeners replace the decorator chain
  ([RFC 0006](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0006-coroutine-pipeline.md)).
- **RFC 9457 `problem+json`** for every error response CoSec writes.
- **A control plane** with revisions, shadow windows before publishing, and grant analysis so no one can grant more
  than they hold ([RFC 0007](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0007-control-plane.md)).
- **A JDK AOT cache** for the gateway and control-plane images, verified in CI on every build
  ([RFC 0001](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0001-target-architecture.md)). Spring AOT and
  GraalVM native images are not supported yet; they are planned for a later 8.x release.

7.x applications have to migrate: policies, permissions and configuration change shape, and `cosec-migrate` converts
7.x data to the 8.x format. [Upgrading](../operations/upgrading.md) lists every change and how to migrate.

## Where 8.0 stands

The 8.x line is released on `main`, currently at
[`8.1.2`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.2), built on Spring Boot 4.2 and CoCache 8.2:

- [`8.0.0`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.0.0) (2026-11-26) delivered the target architecture above
  and settled the public surface ([Stability levels](../architecture/extending.md#stability-levels)).
- [`8.0.1`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.0.1) hardened runtime, control-plane, storage, adapter
  and TypeScript client edge cases.
- [`8.1.0`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.0) froze the `cosec-gateway` edge contracts, added
  external plugin jar loading (`/opt/cosec-gateway-server/plugins`) to the gateway image, and added
  `ServerWebExchanges.securityContextOrNull(Map<String, *>)` for reading a verified `SecurityContext` from
  `RequestData.attributes`.
- [`8.1.1`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.1) fixed two control-plane security bypasses —
  tenant-document grant-analysis condition equality and connection-port enforcement under forwarded headers
  ([After an upgrade from 8.0.0, 8.0.1 or 8.1.0](../operations/upgrading.md#after-an-upgrade-from-8-1-0)) — along with
  skill and documentation fixes.
- [`8.1.2`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.2) fixed five runtime and gateway security issues —
  encoded separators in path parameters, alternate spellings of gateway-owned headers, forwarded/fallback route
  identity isolation, `ReadBody` stripped-credential restoration, and `LocalResponseCache` caller isolation
  ([An upgrade to 8.1.2](../operations/upgrading.md#an-upgrade-to-8-1-2)) — along with maintenance updates.

Each build is tested against the previous release (`cosec-previous`) sharing one Redis and one network. Upcoming 8.x
work — external IdP/JWKS support, store-wide snapshot versioning and promoting experimental APIs — is tracked in
[`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md).

## Release policy

- **Semantic versioning applies from 8.0.0.** Public APIs, `cosec.*` properties and authorization semantics are removed
  or changed only in a major release; ABI validation (`checkKotlinAbi`) holds every published library module to its
  recorded dump. Declarations marked `@ExperimentalCoSecApi` may change in a minor release, noted in the release notes.
- **Two adjacent minor versions run mixed.** From 8.0.0, `8.n` and `8.n+1` run side by side in one deployment,
  whichever is upgraded first, and rolling back one minor version is supported
  ([What is promised](../operations/upgrading.md#what-is-promised)).
- **8.x is not slower than 7.0.** Compiled authorization and pipeline throughput stay at or above 100 % of 7.0 with no
  extra allocation, gated by the comparison benchmark ([Performance](../architecture/overview.md#performance)).

## For 7.x users

- **Upgrade to 8.x.** [Upgrading](../operations/upgrading.md) starts with a migration checklist and lists every change
  by area; `cosec-migrate` converts the 7.x data. Services, gateway and clients move together in the order documented
  there.
- `7.x` receives security and critical fixes until 2027-05-26 (6 months after `8.0.0`); `release/6.1.x` receives
  security fixes only ([`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md)).
- The latest 7.x fix is [7.0.2](https://github.com/Ahoo-Wang/CoSec/releases/tag/v7.0.2): the policy decoder rejects
  malformed policies (unknown fields, scalars where a list belongs, duplicate keys) instead of compiling them to
  something broader. Until you upgrade, run 7.0.2 and check its upgrade note: policies already stored in Redis may fail
  requests until republished.
- The latest advisory is
  [GHSA-2293-jx8h-56m8](https://github.com/Ahoo-Wang/CoSec/security/advisories/GHSA-2293-jx8h-56m8), fixed in 7.0.1 and
  6.1.2.

## How to follow

- [RFC index](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/rfc): design specifications and decisions.
- [`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md): contributor tracker and upcoming
  8.x work (Chinese).
- [Issues](https://github.com/Ahoo-Wang/CoSec/issues) and
  [pull requests](https://github.com/Ahoo-Wang/CoSec/pulls) on GitHub.
