# The client contract

What a client of a CoSec application relies on, as JSON files that both sides test against (`PIP-25`). The words
around it, what a client does with each answer, are in
[Building a client](https://cosec.ahoo.me/integration/clients).

| File | What it holds | Written and checked by |
|---|---|---|
| `problems/<slug>.json` | For each problem type: the status, the response headers, the `application/problem+json` body, and `optionalMembers` (members a body may carry besides, by type: `traceId`) | `runtime:ClientContractTest` |
| `headers.json` | The `CoSec-*` request headers, the request id's grammar, the response headers of each outcome | `runtime:ClientContractTest` |
| `token/composite-token.json` | The token pair's body: its members, which are strings (the values are placeholders). The refresh route's 200 body has exactly these members | `jwt:ClientContractTest` |
| `token/claims.json` | The claims of CoSec's access and refresh tokens, each with its JSON type, `client` (`read`, or `do-not-depend`) and `presence` (`always`, or `optional`) | `jwt:ClientContractTest` |
| `routes/refresh.json`, `routes/logout.json` | What the served refresh and logout routes answer: `cacheControl`, and each case's status, media type and body (`pair`, a problem slug, or none) | `jwt:ClientContractTest` |
| `control/change.json`, `control/change-summary.json`, `control/change-check.json`, `control/conflict.json` | What the control API answers for a change, a listed change, a dry-run change check (`CTL-78`), and a conflict (`CTL-80`): each member with its JSON type, `presence` (`always` or `optional`), and nested object members (`CTL-61`, `CTL-62`) | `control:ClientContractTest` |
| `control/cursor.json`, `control/documents-page.json`, `control/escalations.json`, `control/propagation.json`, `control/instances.json` | Paginated cursor and document listings, escalation reasons, revision propagation, and live snapshot-store reader instances (`CTL-89`) | `control:ClientContractTest` |
| `control/vocabularies.json`, `control/routes.json` | The closed sets the control API writes (a change's `state`, `kind`, `severity`, an escalation's `reason`, a window's outcomes, a decision's `decision`, `cause` and `reason`, a trace entry's `effect` and `outcome`), and the change kinds each route that moves a change writes to the audit stream | `control:ClientContractTest` |

**The code writes these files; nobody edits them by hand.** A test in each module compares what the code answers with
the file and fails on a difference. After an intended change, rewrite the files and commit them with the change:

```bash
./gradlew :runtime:updateClientContract :jwt:updateClientContract :control:updateClientContract
```

**The client is tested against the same files.** `typescript/cosec-fetcher/test/clientContract.test.ts` checks what the
TypeScript client reads, sends and does against each file, its tests' fake server (`test/support/fakeCoSec.ts`) answers
from them, and `wiki/scripts/check-contract.mjs` (`pnpm check:docs`) holds the claims table of `clients.md` to
`token/claims.json`. So a change of a file that the client does not follow fails there, in the same pull request. The files of `control/` are
what a client of the control API relies on (an administration console, a script); the TypeScript client does not
call the control API and does not read them.

**What is compared:** parsed JSON. Every member name, type and value is as the file says, with no member missing and
none extra; member order and whitespace are not part of the contract, and a client must not depend on them.

**Presence of a claim:** derived, never written. A claim is `always` when the token of the smallest subject the
converter issues for (no app, no roles, no session) carries it, and `optional` otherwise. A client that reads an
`optional` claim handles its absence: `aud`, `tenantId`, `roles`, `policies`, `attributes` and `cosec.membership` are
conditional in the converter, and `sid`, `auth_time` and `cosec.generation` are carried by the tokens of a session only, the
only pair that refreshes.

**Compatibility (from 8.0's GA):**
- A removed or changed member, value, status or header is a breaking change for clients: the PR title carries `!`.
- A claim that was `always` and becomes `optional` is one too. A new problem type, a new optional member (listed in
  `optionalMembers`), a new header or a new claim is not. A client
  defaults on a type it does not know, and ignores what it does not read.
