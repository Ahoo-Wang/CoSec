# AGENTS.md — CoSec Wiki (VitePress)

User-facing docs site published at https://cosec.ahoo.me from `main`. English at the root, Chinese under `zh/`. Rules
for changing CoSec itself are in root [`AGENTS.md`](../AGENTS.md).

## Commands

Run from `wiki/`:

```bash
pnpm install
pnpm dev                 # dev server
pnpm check:mermaid       # parses every Mermaid diagram in headless Chrome and checks conventions below
pnpm fix:mermaid         # rewrites <br/> to <br>, adds autonumber to sequence diagrams, etc.
pnpm check:docs          # runs check-docs.mjs, check-legacy.mjs, check-contract.mjs, check-problem-pages.mjs
pnpm check:legacy        # no mention of an API or property removed in 8.0 (RFC 0008 G4)
pnpm check:contract      # en/zh claims tables match contract/token/claims.json
pnpm check:problems      # every problem type in contract/problems/ has a page under public/problems/ (UE-12); --write creates it
pnpm build               # production build; fails on dead links
```

The `docs` job of `.github/workflows/ci.yml` runs `check:docs` and `build`, gated on PRs by `scripts/ci/plan.py`
(`run_docs == 'true'`: changes under `wiki/`, `skills/`, `k8s/`, `schema/`, `contract/`,
`core/document/src/main/kotlin/me/ahoo/cosec/document/format/ProblemTypes.kt`, or root docs, plus non-PR/fallback
runs); the required `CI` check needs it. `.github/workflows/deploy-wiki.yml` runs
`check:mermaid`, `check:docs` and `build` before deploying from `main`; `check:mermaid` does not run on PRs, so run
it locally before pushing diagram changes (needs Chrome; set `CHROME_BIN` if not on `PATH`).

## Structure

Organized by reader task, not module. `.vitepress/config/en.ts` and `.vitepress/config/zh.ts` hold the authoritative
page list and sidebar; `check:docs` fails if they differ or omit a page. Site-wide settings live in
`.vitepress/config/index.ts`.

| Area | Reader | Role |
|---|---|---|
| `guide/` | Evaluating or starting CoSec | Introduction, quick start, concepts, model, security model, roadmap |
| `scenarios/` | Building a use case end to end | Worked scenarios backed by tested `wiki/examples/` inputs |
| `integration/` | Wiring an app or client | Web adapters, authentication, clients, programmatic checks |
| `policies/` | Writing and reviewing rules | Policy language, role permissions, rate limiting, control-plane testing |
| `operations/` | Running in production | Topologies, configuration, storage, deployment, upgrading, observability, troubleshooting |
| `architecture/` | Contributor / deep integrator | Internal pipeline overview and extension points (SPIs) |
| `zh/` | Chinese readers | One-to-one Chinese mirror of everything above |

## Page types

Every page is one type. Do not mix them: a reference that teaches or a guide listing every option hurts both jobs.

| Type | Answers | Shape | Pages |
|---|---|---|---|
| **Guide** | "How do I …?" | Steps/recipes toward one goal; links to references for options | `quick-start`, `scenarios/*`, `integration/*`, `role-permissions`, `rate-limiting`, `testing`, `storage`, `topologies`, `deployment`, `upgrading`, `observability`, `troubleshooting`, `extending` |
| **Reference** | "What does X mean?" | Complete, terse, lookup tables; no narrative | `policies/language`, `operations/configuration` |
| **Explanation** | "Why does it behave this way?" | Concepts, guarantees, trade-offs, diagrams | `introduction`, `concepts`, `model`, `security-model`, `roadmap`, `architecture/overview` |

## One fact, one home

Write each fact in one place; link everywhere else so copies cannot drift. Easy-to-duplicate homes:

| Fact | Home |
|---|---|
| Decision algorithm, candidate order, deny-first/default-deny/fail-closed guarantees & exceptions, boundary, blacklist, break-glass | `guide/security-model.md` |
| Client-controlled inputs (tenant, app, space, remote IP) | `guide/security-model.md#trust-boundaries` |
| Terms (principal, tenant, document, policy, statement, binding, membership, decision) | `guide/concepts.md` |
| Entity relations, document ownership, what stays outside CoSec | `guide/model.md` |
| Mapped vs unmapped request actions | `scenarios/route-maps.md` |
| Module list, dependencies, starter module check (STA-1) | `guide/introduction.md#modules` |
| Deployment topologies | `operations/topologies.md` |
| Reader paths | `guide/introduction.md#where-to-go-next` |
| Outcome-to-HTTP status mapping, problem+json bodies, `CoSec-*` parameters | `integration/web.md` |
| Credentials, membership claims, revocation, API keys | `integration/authentication.md` |
| `AuthorizationChecker`, `explain` | `integration/checks.md` |
| Document fields, action/resource patterns, condition operators & attributes | `policies/language.md` |
| App catalogs, role bindings, app/space scoping | `policies/role-permissions.md` |
| Rate-limit obligations, `RateLimit-*` and `Retry-After` headers | `policies/rate-limiting.md` |
| Control-plane changes (validation, simulate, shadow windows, approval, analysis) | `policies/testing.md` |
| Every `cosec.*` property and default | `operations/configuration.md` |
| Redis keys, publishing, revisions, rollback | `operations/storage.md` |
| Behavior when Redis is unavailable | `operations/storage.md#when-redis-is-unavailable` |
| Decision listeners, audit events, metrics, spans | `operations/observability.md` |
| Migration steps | `operations/upgrading.md` (`operations/upgrading-previews.md` is a placeholder outside the sidebar and `llms.txt`: released notes and two startup messages link it, so it stays one paragraph pointing to notes as of `v8.0.0-rc.2`; nothing else goes there) |
| Request pipeline, invariants & guarding tests, performance numbers | `architecture/overview.md` |
| Extension points (SPIs) | `architecture/extending.md` |

Outside the wiki: contribution/releases in `CONTRIBUTING.md`, agent build rules in root `AGENTS.md`, API details in
KDoc, JSON formats in format descriptors generating `schema/<line>/*.schema.json`.

## Conventions

- **en and zh in pairs.** Every root page has a `zh/` twin with identical headings in the same order. Every Chinese
  heading, including `#`, carries the English slug as an explicit anchor (`## 求值顺序 {#evaluation-order}`).
  `check:docs` compares anchor sets.
- Every page has `title` and `description` frontmatter, then a short paragraph stating audience and problem solved.
- **Verify every claim against code**, not other docs. CoSec makes security decisions: state exactly when a request is
  allowed.
- **Scenario samples are files.** Any document, change body, or route map shown in `scenarios/` lives in
  `wiki/examples/<scenario>/` and is included via `<<< @/examples/...` in both languages. `DocumentationExamplesTest`
  (`./gradlew :conformance:test`) compiles documents, runs `scenarios*/`, decodes change bodies, and loads route maps.
  Any claim about a decision must be a scenario file next to the documents. Examples name no real project.
- **Link to files, never line numbers.** Use relative links (`../policies/language.md#actions`) so `check:docs` and
  `build` verify them.
- Backtick any text containing `<…>` (such as `Mono<T>`), or Vue parses it as HTML.
- **Document 8.0, not what it replaced.** No version-history notes ("since 7.0", "removed in 6.1") and no mention of
  APIs, properties, or versions removed in 8.0. `scripts/check-legacy.mjs` (`check:legacy`, part of `check:docs`)
  scans `wiki/`, `skills/`, `README*.md`, `llms.txt`, `SECURITY.md`, and `k8s/`. Migration text goes in the
  `7.x to 8.0` section of `operations/upgrading.md`, the only exempt section. A deliberate contrast elsewhere requires
  a file-and-term entry with a reason in `ALLOWED` (no inline escape; unused entries fail, so delete them with the
  text).
- **Reader paths.** [Where to go next](guide/introduction.md#where-to-go-next) defines seven paths (evaluator,
  developer, policy author, worked example, operator, client builder, contributor). Every page on a path ends with one
  `**Next:**` line (`**下一步：**` in `zh/`). Adding, removing, or reordering a page means updating that table and
  neighboring `**Next:**` lines in both languages.

## Glossary

Use these terms, and only these, in both languages. Code identifiers, property names and quoted messages stay as in
code.

| English | 中文 | Notes |
|---|---|---|
| principal | 主体 | Who makes the request. Not 用户 or 委托人. |
| anonymous principal / caller | 匿名主体 / 匿名调用方 | Principal id `(0)`. |
| tenant; default tenant; platform tenant; user tenant | 租户；默认租户；平台租户；用户租户 | `(0)`, `(platform)`, any other id. |
| credential | 凭证 | A JWT access token or an API key. Not 凭据. |
| token; access token; refresh token | 令牌；访问令牌；刷新令牌 | Not "Token" in Chinese prose. |
| API key | API key | Not API Key or API 密钥. |
| revocation, revoke | 吊销 | Not 撤销 or 注销. Taking a change or document back is 回滚 or 恢复, never 撤销 or 吊销. |
| membership; membership claims | 成员关系；成员关系声明 | |
| app; space; default space | 应用；空间；默认空间 | |
| scope | 作用域 | A resolved tenant, app and space, with the roles there. |
| document; platform / app / tenant document | 文档；平台文档 / 应用文档 / 租户文档 | |
| snapshot; revision | 快照；修订 | |
| policy; statement; action; resource; condition | 策略；语句；动作；资源；条件 | |
| binding; attachment (attached policy) | 绑定；附加策略 | |
| role; role binding | 角色；角色绑定 | |
| subject (of a binding) | 授予对象 | Who a binding grants to: anyone, a principal or a role. |
| subject (`subject.*`, the requesting principal) | 主体 | The principal making the request; never 授予对象. |
| catalog; permission | 目录；权限 | Permission catalog: 权限目录. |
| boundary | 边界 | The platform boundary of a tenant. |
| break-glass | break-glass | Keep the English term. |
| effect: allow / deny | 效果：允许 / 拒绝 | `ALLOW`, `DENY` stay in English. |
| decision: Permit / Deny / Indeterminate | 决策：Permit / Deny / Indeterminate | Keep the three names in English. |
| obligation | 义务 | Rate limits run as obligations after a Permit. |
| evaluation order; candidate order | 求值顺序；候选顺序 | |
| deny first | 拒绝优先 | |
| default deny | 默认拒绝 | |
| fail closed; fail open | 失败即拒绝；失败即放行 | Not the English phrase in Chinese prose. |
| trust boundary | 信任边界 | |
| store of record | 权威存储 | Redis for snapshot documents. |
| local copy | 本地副本 | CoCache's in-process copy of a Redis value. |
| control plane; data plane | 控制面；数据面 | |
| change; change request | 变更；变更请求 | |
| candidate; shadow window | 候选；影子窗口 | |
| publish; rollback | 发布；回滚 | |
| security context | 安全上下文 | |
| route map | 路由映射 | |
| attribute; external attribute; attribute provider | 属性；外部属性；属性提供者 | |
| rate limit rule; permit | 限流规则；许可 | |
| decision listener; audit event | 决策监听器；审计事件 | |
| problem (problem+json) | problem | Keep the English term. |
| explain | explain、解释 | The API is named `explain`. |

## Mermaid

`vitepress-plugin-mermaid` renders ` ```mermaid ` blocks via `<Mermaid>` (`.vitepress/theme/Mermaid.vue`) for
light/dark theme, zoom, and expanded view:

- Add a diagram only when it explains a mechanism (request path, decision, sequence) better than prose.
- Line breaks in labels: `<br>`, never `<br/>`.
- Sequence diagrams must start with `autonumber` (so prose can reference step numbers). Never put `;` in sequence
  message text; Mermaid reads it as a statement separator.
- No per-node `style`, `classDef`, or colors: the theme handles light and dark mode.
- Run `pnpm check:mermaid` before pushing (fails on `<br/>` or sequence diagrams without `autonumber`;
  `pnpm fix:mermaid` fixes both).
