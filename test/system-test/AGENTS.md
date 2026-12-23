# AGENTS.md — `test/system-test`

Module rules for `test/system-test/` (and `test/system-behind/`, `test/system-auth/`, `test/system-enforcer/`).
Universal invariants, boundaries, and feedback commands live in the root [`AGENTS.md`](../../AGENTS.md). See also
[`README.md`](README.md) and [`wiki/operations/deployment.md#the-system-test`](../../wiki/operations/deployment.md#the-system-test).

## Scope & deployments

- The system test is the last gate before a release candidate: the gateway image built from the commit, the services of
  `test/system-*` (service behind the gateway, token-issuing IAM, Spring MVC enforcer), Redis, Kafka, and the control
  plane in **both** deployments (two replicas of the control-plane host image with an IAM calling its service port, and
  an IAM embedding the control plane — `.github/workflows/system-test.yml` runs the suite once for each), plus `k8s/` on
  `kind` and TypeScript client scenarios (`pnpm test:system`).
- Driven over the network **only** under Docker Compose by `system-test.yml`.

## Rules

- `:system-test:check` runs **only** the harness's own tests; full scenarios run in `:system-test:systemTest` against a
  running stack.
- **No sleeps or retries**: a scenario waits for a property within a bound named after it — **never** a fixed sleep or a
  retry.
- **PR requirement**: a change to `platform/**`, `k8s/**`, or `test/system-*/**` needs a green `system-test.yml` run. A
  changed value a scenario reads (a metric tag, audit field, port, or probe path), wherever it is made, changes its
  scenario in the same PR.

## Commands

```bash
gh workflow run system-test.yml --ref main -f ref=<sha>
# Published gateway image:   -f image=ghcr.io/ahoo-wang/cosec-gateway:<tag>
# Cross-version (RFC 0014):  -f previous=<release>
(cd typescript && pnpm test:system)   # against an already-running system-test stack
```
