# Submitting app-chain messages

Submit ordinary commands with `POST /api/v1/app-chain/chains/{chainId}/messages`
(under the configured API prefix), or Java `AppChainGateway.submit(topic, body)`.
The request accepts `topic` and either text `body` or encoded `bodyHex`.
Authentication and topic permissions still apply.

| Response | Meaning | Next step |
|---|---|---|
| **202** with `messageId` | Locally admitted, retained, and offered for diffusion; this node keeps it in play until it is finalized or expires (see [What 202 promises](#what-202-promises)) | Wait for inclusion and inspect the application's result; this is not finality or business success |
| **400** with `code` (and sometimes `details`) | The selected application rejected local admission before pool retention or relay | Correct the command or applicable configuration before submitting again |
| **429** | The local pending pool reached its local submission limit (`pool.local-submit-limit-percent`, 75% of `pool.max-messages` by default) or is full; the message was not relayed | Retry after backpressure clears |
| **503** | Application admission is unavailable, the chain is stopped/paused, or this node is not a member at the next height (for example a joiner whose membership epoch is scheduled but not yet active) | Investigate node health and operator diagnostics before retrying; a joiner can submit once status `memberActiveForNextBlock` is `true` |

Malformed HTTP input and envelope limits can also produce **400** through the
existing request validation path; these responses need not carry an application
`code`. Declared application reasons use at most 32 ASCII uppercase letters or
underscores. Other reason text is replaced with `APPLICATION_REJECTED`; the
response never includes arbitrary plugin rejection prose or callback exception
text. Symbolic reasons must be public diagnostics, not secrets encoded as codes.

A rejection can also carry structured `details` that name what refused it, for
example a declarative admission rule:

```json
{"code": "ADMISSION_RULE_DENIED",
 "details": {"rule": "transfer-limit", "deny": "TRANSFER_LIMIT_EXCEEDED"}}
```

Only three detail keys exist, each with a fixed grammar: `rule`
(`[a-z][a-z0-9-]{0,62}`), `deny` (`[A-Z][A-Z0-9_]{0,62}`) and `write` (an
integer 0..65535, the index of a refused write in a batch). Unknown keys and
values that fail their grammar are dropped, never echoed, and a reason replaced
by `APPLICATION_REJECTED` keeps no details. The body has no `details` member
when none survived, so it keeps its historical `{"code": ...}` shape. Plugins
supply details with `AdmissionResult.reject(code, details)`; the host never
parses them from the reason text. Details describe local admission only; they
are not a finalized receipt.

## What local admission checks

For **all sequenced machines**, the host calls `validateForBlock` using the next
candidate height and one coherent committed-state snapshot. This uses the
current height-selected application configuration, not the genesis profile.
The callback is read-only, may run concurrently, and must not retain its reader.
Unexpected callback exceptions or a null result produce generic unavailability,
not a malformed-command or business-rejection result.
The callback sees a provisional envelope: topic, body, sender and expiry are
final, but the message ID, sender-seq and signature are placeholders. The node
assigns the seq after admission, when it pools and relays the message, so its
own messages enter the pool in sender-seq order. A submission whose admission
outlasts its TTL, or spans a node stop, is refused with **503** and nothing is
pooled or relayed; retry it.

Explicit diffusion-only configurations do not create an application ledger or
candidate block. They retain the transport-only submission behavior and skip
the application callback. Reserved framework commands have separate privileged
entry points; ordinary submission cannot use `~` topics, except
`~topics/registry`, which carries owner-signed topic-registry commands (ADR
app-layer/039). On a chain with topics enabled, every submission is first
checked against the committed registry (command admission, or the write check
on ordinary topics); a refusal returns its `TOPIC_*` code and the message is
neither pooled nor relayed.

## Accepted is not finalized

Proposal selection checks admission again against its actual predecessor state.
State can change between submission and selection. A message accepted locally
may therefore never be included, and even an included message can fail an
application rule. Check inclusion and the application's receipt/state rather
than treating **202** as success.

### What 202 promises

**202** means this node checked the message, signed it, holds it in memory and
offered it to its peers, and that it keeps the message in play until it is
finalized or its TTL (`default-ttl-seconds`, 600 s by default) runs out,
unless this node restarts first. Pending messages live in memory only: a
**202** does not survive a restart of the node that gave it.

Gossip is best-effort, so a peer can lose the relayed copy (for example when
its pool is full). Once a later message from this node is finalized first, the
lost one can never be finalized under its seq. The node then signs the same
topic, body and expiry again under a new seq, pools it and relays it. Its
message ID changes; `GET /messages/{oldId}` on this node then answers with the
finalized message under its new ID (`resequencedFrom` names the old one), or
**404** with `status: RESEQUENCED` and `currentMessageId` while no message
under the new ID is final on this node. `GET /messages/{oldId}/proof` and
`/proof-package` answer **404** with the same `status` and `currentMessageId`:
fetch the proof under `currentMessageId`. `RESEQUENCED` only names the current
ID; it is not a claim that the message is still pending. Read the result under
`currentMessageId`; the answer there (final, **404** after expiry = not included
under that ID, or **410** `PRUNED`) is the answer for the message.
`GET /messages/{id}` is the one resolver of an old ID: every other route keyed
by a message ID (proofs, `evidence/{id}`, `topics/receipts/{id}`, and the
ledgers' own receipt routes) is keyed by the current ID, and the framework
routes answer an old ID with the same **404** `status` and `currentMessageId`.

The alias is best effort: it lives on the node that answered 202, in memory,
kept past the message's expiry (bounded, oldest out first) and gone on a
restart of that node, and other members never have it. A plain **404** for an
ID that was answered 202 therefore does not prove that the message was not
included. IDs your application puts in the
body, such as a payment's intent ID, never change. An application that is not
idempotent must carry its own idempotency key in the body and look results up
by it, or set `message.resequence.max-attempts: 0` so message IDs stay stable
(lost messages then end as `DROPPED_STALE`).

Before a message is sequenced again, the node runs local admission on it once
more. A message admission now refuses, and one already sequenced again
`message.resequence.max-attempts` times (default 3, at most 16), is dropped:
`GET /messages/{id}` answers **410** with `status: DROPPED_STALE`, and you can
resubmit it. Re-sequencing starts only once a later message from this node is
finalized; a lost message with no later one behind it expires at its TTL.

When the network is saturated, the node answers **429** instead of **202**:
local submissions stop at the local submission limit, so the remaining room in
every member's pool is kept for relayed copies.
Governance commands, privileged commands and effect cancels are never refused
because the node already tracks as many accepted messages as its pool holds. In
that state they are pooled but not sequenced again if they are lost, so resubmit
them if they do not finalize.

A finalized business rejection is different from an early **400**: its message
ID is already consumed. Submit a new signed envelope to retry after correcting
the cause; replaying the old ID does not rerun the command. The host does not
fabricate a finalized receipt for an early local rejection.

See [Yano ADR-008.1](https://github.com/bloxbean/yano/blob/main/adr/app-layer/008.1-iteration1-correctness-operator-safety.md)
for the admission and backpressure contract.

## Operator diagnostics

The Prometheus endpoint `/q/metrics` exposes these per-chain function counters
(Micrometer names use dots and omit `_total`):

| Metric | Tags | Meaning |
|---|---|---|
| `yano_appchain_admission_rejected_total` | `chain`, `code="APPLICATION_REJECTED"` | One increment for each rejected ordinary local application admission, before pool retention or relay |
| `yano_appchain_admission_unavailable_total` | `chain`, `code="CALLBACK_FAILED"` | One increment when the admission callback throws a nonfatal failure or returns null |
| `yano_appchain_admission_unavailable_total` | `chain`, `code="STATE_UNAVAILABLE"` | One increment when sequenced local admission has no ledger available |

Codes are a fixed host-owned vocabulary. All plugin rejection reasons, including
valid symbolic response codes, aggregate into `APPLICATION_REJECTED`; plugin
prose, exception messages, topics, and message IDs never become metric tags.
The counters use runtime-owned atomic totals and the existing cached status
snapshot (approximately one second). Scraping does not invoke admission, and
failed or missing status reads retain the last observed total. Totals live for
the subsystem instance; a node restart resets them. Metrics collection is outside
the submission path and cannot change its result.

These counters exclude proposal-time revalidation, incoming diffusion, privileged
system submission, pool-full rejection, and transport/request validation. Explicit
diffusion-only mode skips local application admission and leaves these totals at
zero. Unavailability is separate from application rejection; these are not counts
of every HTTP 400/503 response (for example, stopped/paused checks and snapshot
capture failures are outside these counters). REST mapping and repeated scrapes
do not count a decision again.

The logger category `org.yanoproject.x.framework.cardano.AppChainSubsystem.admission`
records unexpected callback failures at **WARN**, including candidate height,
exception/cause class names, and bounded stack locations. It does not attach the
Throwable or include exception messages, source bodies, authentication proofs,
or keys. REST continues to return only generic unavailability.

**DEBUG** on that category logs declared rejection codes and up to 512 characters
of escaped rejection prose. It is disabled at ordinary INFO/WARN configurations.
Control characters and non-ASCII text are escaped, and long reasons are truncated
to prevent multi-line injection or unbounded output. This is **not redaction**:
application-provided prose may contain sensitive data. Enable it narrowly for
trusted operator diagnosis; do not casually enable, retain, or export these logs.
