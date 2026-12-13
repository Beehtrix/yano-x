# Declarative event bindings

New to bindings? Follow the [beginner-to-advanced developer learning path](bindings/README.md)
for runnable examples, Java integration, graphical tooling and deployment guidance.

Status: experimental, undergoing ADR-031.1 qualification. Do not use this
profile as a production compatibility promise.

Declarative composites connect existing state-machine commands through bounded
event bindings. For example, registering an order can open an approval round;
the threshold-reaching vote can append an audit entry in the same atomic
cascade. Application authors configure these connections without implementing
a Java coordinator. Nodes execute canonical binary IR, not YAML or a scripting
engine.

Start with [procurement](../../examples/bindings/procurement.yaml) or
[approval-gated attestation](../../examples/bindings/attestation.yaml).
See [the CLI guide](DECLARATIVE_BINDINGS_CLI.md) for compilation, validation,
graphing, and deterministic fixture execution.

## Mental model

Each component has an instance id, its own state namespace, a catalog-selected
machine, normalized committed settings, and a distinct ingress topic. Two
instances of the same machine remain independent. A binding selects a source
component and event, optionally checks conditions, then builds a command for
another component or an effect intent.

One source message and its derived commands form one breadth-first cascade.
Later commands see earlier planned changes. All business writes and effect
intents commit only if every step succeeds. A rejection discards those plans
and stores an authenticated explanation. Work already attempted remains
charged, so repeatedly failing cascades cannot evade block limits. Storage
corruption or infrastructure errors abort the host block transaction; they
are not ordinary business rejections.

Human approval is not synchronous: the proposal commits in one cascade, votes
arrive in later source messages, and only a threshold-reaching vote produces
the approved event. An external effect is an outbox boundary, not a synchronous
call or exactly-once delivery guarantee.

## Authoring rules

- YAML order controls component and binding order. Changing either changes
  the committed program. Configuration defaults are normalized before hashing.
- Event fields are signed 64-bit integers, booleans, text, or bytes. Nested
  values travel as canonical CBOR bytes. There is no implicit bytes/text
  conversion: use `hex`, `utf8-bytes`, or a documented codec explicitly.
- `when` clauses are a short-circuiting conjunction. `expr` accepts the
  restricted `yano-x-cel-v1` profile: checked integer arithmetic, comparisons,
  boolean logic, a lazy conditional, bounded concatenation, `size` (UTF-8 bytes
  of text, length of bytes) and `startsWith`. Admission rules also quantify over
  a kernel's write view with `writes.all(w, …)` and `writes.exists(w, …)`.
  Other loops and comprehensions, floating point, arbitrary functions, and Java
  access are rejected.
- Lookups read one logical key from a named participant, including earlier
  cascade writes. The owner converts the logical key to its canonical local
  key. Map lookups use canonical `[collectionId, applicationKey]` bytes.
  Lookups cannot enumerate or read another namespace implicitly.
- Every evidence field must copy an event field directly. A literal, function,
  or expression cannot manufacture an actor signature or approval reference.
  The target still verifies the action, signer, policy, deadline, and one-use
  consumption. Raw command forwarding is forbidden if any target command
  accepts evidence.
- Command edges must be acyclic. All byte, depth, fan-out, function, and work
  limits are committed in the IR. The expression-named work budgets also
  cover non-CEL conditions, functions, lookups, event decoding, and copies.

Standalone balances retain their existing arbitrary-precision behavior. The
declarative native-event path rejects values outside signed int64 with
`BALANCE_EVENT_RANGE`; it never rounds or truncates them. Approvals configured
with the legacy on-approved effect do not expose a composable kernel: use an
explicit effect binding instead of enabling both activation paths.

## Language reference

Field clauses support `eq`/`ne` on equal scalar types, `lt`/`le`/`gt`/`ge` on
integers, and `in`/`exists`/`absent` on text, bytes, or integers. `in` has at
most 64 operands. Lookup clauses support existence, absence, equality to a
byte literal, or equality to a byte-valued event field. Clauses execute in
declaration order and stop at the first false result; an evaluation error
rejects the cascade instead of silently skipping it.

Mapping sources are `{field: name}`, `{context: name}`, `{literal: value}`,
`{fn: id, args: [...]}`, or `{expr: '...'}`. `{field}` reads the triggering
event; `{context}` (and `context.<name>` in CEL) reads the step that produced
it: `height`, `sender` (the source message's sender), `derived`, `depth` and
`binding` (empty for the source command). There is no timestamp. Command field
mappings follow the target's declared codec layout, not YAML key order.
`map: identity` is for effects only. `rawBody` forwards a byte-valued event
field and is subject to the evidence restriction. Functions nest at most two
levels, with at most eight arguments per call.

| Function | Inputs → output |
|---|---|
| `blake2b-256`, `sha-256` | Bytes or UTF-8 text → 32 hash bytes |
| `concat` | 2–8 values, all text or all bytes → joined value of the same type |
| `utf8-bytes` | Text → UTF-8 bytes |
| `hex` | Bytes → lowercase hexadecimal text |
| `byte-length` | Bytes or text → byte count; text counts UTF-8 bytes |
| `cbor-encode` | One scalar → canonical CBOR bytes |
| `cbor-field` | Canonical scalar-valued CBOR map bytes and text key → scalar field |

There is no automatic JSON/CBOR conversion, nested map traversal, regex,
network lookup, clock, or random input. `cbor-field` rejects malformed maps
and missing fields. Input and output sizes are bounded, including UTF-8
conversion and concatenation.

All limits below are positive committed integers. Larger values are not
node-local tuning overrides; changing them changes the profile.

| Limit | Default | Maximum |
|---|---:|---:|
| `maxCascadeDepth` | 8 | 32 |
| `maxDerivedPerSourceMessage` | 32 | 256 |
| `maxDerivedPerBlock` | 4,096 | 65,536 |
| `maxEventPayloadBytes` | 65,536 | 65,536 |
| `maxLookupsPerCondition` | 2 | 4 |
| `maxFunctionCallsPerMapping` | 8 | 16 |
| `maxFunctionInputBytes` | 65,536 | 65,536 |
| `maxExpressionNodes` | 128 | 512 |
| `maxExpressionDepth` | 16 | 32 |
| `maxExpressionValueBytes` | 65,536 | 65,536 |
| `maxExpressionWorkPerCascade` | 1,048,576 | 4,194,304 |
| `maxExpressionWorkPerBlock` | 33,554,432 | 67,108,864 |
| `maxRulesPerComponent` | 4 | 16 |
| `afterEventsPerBlock` | 32 | 4,096 |

Documents additionally cap components at 16, bindings at 256, clauses per
binding at 8, assignments per mapping at 16, admission rules at 64, clauses per
rule at 8, and parameters per rule at 16. IR and receipts each cap
encoded bytes at 65,536. A profile's enclosing encoding can impose a tighter
effective IR size. Work counters charge attempted work even when a cascade
rejects; receipt replay does not repeat the work.

Size and work are separate bounds. The defaults accommodate a near-64-KiB
baseline raw-body tee, not arbitrary maximum-size fan-out. For a synthetic
`source.v1` command with 65,369 body bytes, one raw-body forward to an unbound
target costs 392,650 cascade units and 196,278 shared block units. With no other
binding work, the default block allowance fits 170 such cascades. A selected
60-KiB native event alone costs at least 61,441 shared units to decode, allowing
at most 546 per default block; conditions, mappings and derived execution reduce
that number. Unselected events from an original source do not charge shared
decoding work; derived-step event decoding still does, even without subscribers.
Test the intended payloads, fan-out and block throughput together before pinning
the profile. Explicit old limits remain unchanged when decoded.

## Admission rules

A document may declare forbid-only rules (ADR-031.3) and attach them to
components. Every attached rule must hold for each command the component
receives, whether submitted directly or derived by a binding, at every depth.
A rule never grants authority, changes a command, or replaces the kernel's own
admission and decision. Rules, parameters and attachments are part of the
committed IR and profile.

```yaml
  rules:
    - id: transfer-limit            # unique across rules and bindings
      command: transfer             # optional; needs a command-selectable kernel
      deny: TRANSFER_LIMIT_EXCEEDED # [A-Z][A-Z0-9_]*, not ADMISSION_RULE_*
      params:
        maxAmount: {type: integer}  # integer, text, bytes, boolean or binding; optional default
      require:                      # 1-8 clauses, all must hold, in order
        - expr: 'command.amount <= params.maxAmount'
  components:
    - id: points
      machine: balances
      admission:                    # attachment order is evaluation order
        - rule: transfer-limit
          params: {maxAmount: 10000}
```

Scopes by use site:

| Scope | Bindings | Rules |
|---|---|---|
| `event.*` / `{field}` | yes | no |
| `context.*` / `{context}` | the producing step | the step being admitted |
| `command.*` / `{command}` | no | DATA fields of the selected command only |
| `params.*` / `{param}` | no | the attachment's normalized values |
| `config.*` / `{config}` | no | the component's normalized configuration |
| `facts.*` / `{fact}` | no | facts the kernel declares |
| `reads.*` | no | the rule's declared reads (`present`, view fields, `value.<member>`) |
| `writes` | no | `writes.all(w, …)` / `writes.exists(w, …)` over the kernel's write view |

`in` tests text membership and is available only in rules; a text-set fact is
readable only as the right-hand operand of `in`. Evidence fields are never
readable (`RULE_EVIDENCE_READ`). Rule clauses are `expr` or `lookup`
(`exists`, `absent`, or `eq`); a lookup reads a declared component's state as
the cascade left it. Lookup and read keys use only `context`, `command`,
`params`, `config` and `facts`.

A rule may declare up to four reads of other components' value views
(ADR-031.4):

```yaml
      reads:                        # 0-4, sorted by name in the IR
        limits: {component: registry, namespace: settings, key: {literal: "transfer"}}
```

Reads run before the clauses through the cascade's state. A read failure records
clause `-1`; receipts never carry read values or write contents, only the deny
code, the clause and the deciding write's index.

Evaluation happens in two slots per step. Rules that read neither facts nor
write coverage run after the kernel's `admit` hooks and before any work is
reserved. Rules that read facts or coverage run only after the kernel approved
the command, with the exact facts of that approval. Attachment order holds
within each slot; the first failing rule decides, and later rules are neither
evaluated nor charged. Rule work is charged to both expression budgets,
including for refusals, and never refunded.

| Receipt code | Meaning |
|---|---|
| `ADMISSION_RULE_DENIED` | a clause did not hold; the step's trace names the rule, clause and deny code |
| `ADMISSION_RULE_ERROR` | a clause or read could not be evaluated (absent fact, unguarded absent read, refused read key, division by zero); fails closed |
| `ADMISSION_RULE_INPUT` | the command view, the kernel's fact values, a decoded read or the write view broke its declaration (clause `-1`) |
| `EXPRESSION_CAPACITY_EXCEEDED` | cascade or block expression work was exhausted |

Every receipt step records `rules = [heldCount, failure]`, where the
failure is `[ruleId, failedClause, denyCode, writeIndex]`. A refused step
rejects its source message: the whole cascade, including the source command, is
rolled back; no business state is written, only the receipt, framework
accounting, and any non-refundable crypto work already reserved. A rule whose
clauses are all expressions reading only `command.*`, `params.*`, `config.*` and
write content is static and is also evaluated at local ingress. REST callers get
HTTP 400 with `{"code": "ADMISSION_RULE_DENIED", "details": {"rule": …,
"deny": …}}` (bloxbean/yano#153), plus `"write"` when a quantifier decided;
`bindings dry-run` shows `ADMISSION_RULE_DENIED/<rule>/<denyCode>`.

Kernels that declare facts:

| Machine | Facts |
|---|---|
| `authenticated-map-component` | `senderMember` (boolean), `collections` (text set) |
| governed `authenticated-map-component` | also `directActorCount`, `approvalCount`; for exactly one direct actor `actorId`, `organizationId`, `role`, `roles` (text set), `policyId` |
| `governed-role-approvals` | `actorId`, `organizationId`, `roles` (text set), `action`, `policyId`, `policyRevision` |
| `balances` | `balanceAfter` (mint), `fromBalanceAfter` and `toBalanceAfter` (transfer) |
| `kv-registry` | `existed`, `valueLength` (put) |
| `doc-trail` | `countAfter`, `first` |
| `approvals` | `approverCountAfter`, `required`, `approvedNow`, `proposerIsSender` |

The stock facts are post-state facts (bloxbean/yano-x#25): each equals the value
the kernel's own event reports after an approved command. A multi-actor map
batch establishes counts only; reading `facts.roles` for it fails closed. Value
views, the map write view and its coverage are listed in
[Typed views](bindings/08-typed-views.md) with the recipes and patterns.

## Owned topics and after-commit events

Some machines do more than decide commands: the `asset-payments` ledger also
applies L1 observations, governance and issuer commands. A component lists
those topics under `ownedTopics` (at most 64; the compiler sorts them). An owned
topic reaches the component's own `apply` directly, never the binding engine,
so its messages run no rules or bindings. Ordinary topics, `~l1/<observer-id>`
and `~governance/<id>` are allowed; any other `~` topic is refused.

```yaml
components:
  - id: payments
    machine: asset-payments
    topic: shop.payments.v1          # intents arrive here, through the kernel
    maxEffectsPerBlock: 1
    ownedTopics: [~l1/deposits, ~l1/payouts, ~l1/exitmode, ~l1/forced,
                  ~governance/asset-payments, asset-payments.issuer, asset-payments.kyc]
```

A payments component must own every topic its ledger handles and may not own
`asset-payments.intents`: its intents come only through its ingress topic and
the kernel, so rules see them. Its component id is the ledger's `component-id`,
at most 21 characters, and the scripts take the component's key layout as
parameters: its vaults, inbox and exit-mode thread are its own scripts. A
settling node's `effects.executors.asset-settlement.component-id` must name the
same component, and its vaults must be the registry's: a settling node refuses
to start when a registered vault's script hash or address is not the one it
derives. The scripts also pin the application id the anchor carries, which
is the chain's state machine id: `declarative-composite`, not `asset-payments`.
A settling node whose `effects.executors.asset-settlement.anchor.application-id`
names another refuses to start. An exit-app manifest of a composite chain sets
`anchor.applicationId` to `declarative-composite` and keeps
`chain.applicationId` as `asset-payments` for the payments domain id. A payments component needs the escape hatch (a forced inbox and an
exit-mode observer), and, on a chain with effects, `maxEffectsPerBlock` of at
least 1 for its settlement batches.

A step that changes state outside a command can still be a binding source. A
machine declares such **after-commit events** (for `asset-payments`:
`asset-payments.deposit.recorded.v1`, `asset-payments.payout.confirmed.v1` and
`asset-payments.forced.recorded.v1`). When a binding subscribes to one, the
component writes the event into its bounded queue (4,096 entries) in the same
write set as the change itself. Each block drains the queue before any message
source, at most `afterEventsPerBlock` events and half of each block budget. An
event the budget stops stays queued for the next block; one that fails on its
own is final, with its receipt, and does not block the queue. One exception: an
event that is the block's first cascade, on a fresh half-budget, and still does
not fit never will, so it is rejected finally (`CAPACITY_EXCEEDED`, with its
receipt) and dequeued instead of blocking the queue. Only a binding whose conditions
match is stopped by a spent derived allowance; an event that matches none
completes. An event is drained by the bindings of the workflow generation it
was queued under, within that generation's own half-budgets, so a later
profile that lowers a budget does not reject it. Each queued event has its own
receipt, under the source id `blake2b-256("after" ‖ componentId ‖
u64(eventId))`.

A full queue drops the new event and never the change that raised it. The
workflow's operational status reports, for each component, `afterQueued`,
`afterDropped` and `lastDroppedId`; the payments diagnostics count
`after.dropped.<event>`, and the gateway doctor warns while the count is not
zero. A drop is not replayed: reconcile from the committed records.

The compiler and the provider refuse an after-commit binding when
`maxDerivedPerBlock` is below 2, or when its cascade can reach an effect and the
components' summed `maxEffectsPerBlock` is below 2, because queued events may
use only half of each budget.

## Submission validity and retry

The event limit covers encoded **body plus metadata**, not just raw command
bytes. The baseline event's body, topic, sender, message ID, hash and length are
materialized only when a binding subscribes to `composite.command-accepted.v1`.
For those subscribers, the default event cap allows slightly less than 64 KiB of
command bytes, depending on metadata length. Without baseline subscribers, there
is no wrapper-induced command cap: normal host and kernel limits still apply.
No truncation occurs. Native events embedding a value have their own overhead;
near-maximum inputs can still produce an execution-time native-event rejection.

There are two different outcomes:

| Outcome | Meaning | What the client should do |
|---|---|---|
| HTTP 400 with `COMMAND_PAYLOAD_TOO_LARGE` | The source's baseline event cannot fit; nothing was pooled or relayed | Reduce the encoded command and submit again |
| HTTP 400 with `COMMAND_WORK_EXCEEDED` | Mandatory source work cannot fit even an empty allowance | Reduce the command or revise the authored profile for a new deployment/qualified upgrade |
| HTTP 202 | Submission accepted into the host's processing path, not business success | Wait for finalization and inspect the binding receipt |
| Finalized rejected receipt | Dynamic state, a derived command/event, or remaining work/effect capacity rejected the cascade | Correct the cause, then submit a fresh signed message; a capacity retry may succeed in a later block |

Application admission uses the active candidate-height profile; block admission
checks again. The binding admission check does not simulate stateful authorization
or future derived execution and does not reserve node-local block capacity.
It checks the codec and the kernel's separate stateless admission hook for
command/configuration-only bounds. Context-dependent admission still runs during
execution; no synthetic block context is invented. These bundles need plugin API
level 12 with the ADR-031.3 and ADR-031.4 host contract: kernel-declared rule
facts, value views and write views. Yano `0.1.0-pre18` is the first release with
that contract. Level 12 alone does not identify it, because the typed-view API was
added to level 12 without a new level. Use the host that ships in the Yano X
distribution the bundles came from.

A finalized rejection rolls back all business changes and effects for that source,
not the whole block. The receipt remains terminal for its message ID. Replaying
the identical ID returns the original result; a new ID does not bypass business
idempotency, authorization, or one-use approval rules. Ordinary REST resubmission
creates a newly signed envelope/ID.

Command preparation is reserved before kernel facts/decisions. Fixed source work
charges the per-cascade budget only; the host already bounds source message bytes
and count. Selected-event decoding and binding conditions, lookups, mappings,
functions and expressions also charge the shared block budget. All derived-command
dispatch and preparation remain block-charged, including targets with no outgoing
bindings, because host input limits do not bound internal amplification.

Work is never refunded on rejection. Exhausted binding work does not prevent an
independent source with no bindings from proceeding; the next block starts fresh.
The larger authoring defaults above accommodate the advertised full-size tee.
Not every maximum-size cascade fits: select and test event, mapping, fan-out
and work limits together.

Declarative workflow/profile version 1.1.0 introduced this reservation order.
Version 1.2.0 kept it and runs the admission-slot rules before any work is
reserved. The current version, 1.3.0 (ADR-066), keeps both and drains queued
after-commit events before the block's message sources. Explicit IR limits are preserved on decode. Recompiling
YAML with omitted limits uses the defaults above and changes the committed
identity; do not replace a retained deployment from an earlier version in place
(see the [upgrade reference](DECLARATIVE_BINDINGS_UPGRADES.md#current-execution-version-boundary)).

## Why did a binding not fire?

First query the source receipt and inspect its overall outcome. A `PLANNED`
step inside a rejected receipt did **not** commit. For each considered binding,
`failedClause` is the zero-based first false/error clause, or `-1` if all
clauses matched. A binding-level budget failure before the first clause also
uses `-1`; the rejected step and code distinguish it. Unvisited bindings are
not invented in the trace. Capacity fallback can omit non-failed history and,
if needed, the failed step's event names. It always preserves the failed step,
its original code, and every visited condition record, including the failing
binding and clause. The overall receipt code reports `RECEIPT_CAPACITY_EXCEEDED`.

Reproduce with `bindings dry-run` using the exact committed IR, block height,
timestamp, message order, and pre-block state fixture. This explains execution;
it does not authenticate the fixture or prove its root. To go from an HTTP
answer to the code that explains it, use
[where did my command stop?](bindings/05-operations-and-upgrades.md#where-did-my-command-stop).

| Codes | Meaning / next check |
|---|---|
| `UNKNOWN_BINDING_SOURCE` | Ingress only (HTTP 400): the topic is not any component's ingress topic; nothing is pooled and there is no receipt |
| `COMMAND_PAYLOAD_TOO_LARGE`, `COMMAND_WORK_EXCEEDED` | Command baseline cannot fit its encoded event or mandatory work allowance; source admission rejects early, derived commands reject the cascade |
| `MALFORMED_SOURCE_COMMAND` | The source codec rejected its bytes; correct the encoding before resubmission |
| `LIMIT_DEPTH`, `LIMIT_FANOUT`, `CAPACITY_EXCEEDED` | Cascade depth, source fan-out, or block derivation budget exhausted |
| `EXPRESSION_CAPACITY_EXCEEDED` | Binding-language work budget exhausted, including non-CEL operations |
| `EVENT_PAYLOAD_TOO_LARGE`, `RECEIPT_CAPACITY_EXCEEDED` | Event or authenticated trace exceeded its byte/record cap |
| `EXPRESSION_VALUE_LIMIT`, `FUNCTION_INPUT_LIMIT`, `FUNCTION_OUTPUT_LIMIT` | Intermediate value or function byte bound exceeded |
| `LOOKUP_KEY_LIMIT`, `STATE_KEY_LIMIT` | Logical or namespaced physical key exceeded its bound |
| `EFFECT_CAPACITY_EXCEEDED`, `EFFECT_PAYLOAD_LIMIT`, `EFFECT_EXPIRY_LIMIT` | Workflow quota or host effect profile rejected the planned intent |
| `CRYPTO_WORK_EXCEEDED` | Shared owner-scoped cryptographic-work budget exhausted |
| `EXPRESSION_OVERFLOW`, `EXPRESSION_DIVISION_BY_ZERO` | Checked signed-int64 arithmetic failed |
| `EXPRESSION_MISSING_FIELD`, `EXPRESSION_TYPE_ERROR`, `EVENT_MISSING_FIELD`, `EVENT_TYPE_ERROR` | Produced event does not satisfy the selected expression/schema |
| `FUNCTION_INVALID_CBOR`, `FUNCTION_MISSING_FIELD` | `cbor-field` input is malformed or lacks the requested key |
| `LOOKUP_KEY_TYPE`, `LOOKUP_KEY_INVALID`, `MAPPING_MISSING_FIELD`, `MAPPING_TYPE_ERROR`, `INVALID_UNICODE` | Mapping or logical-key decoding failed |
| `MALFORMED_DERIVED_COMMAND`, `ADMISSION` | Target codec or admission rejected the command |
| `ADMISSION_RULE_DENIED`, `ADMISSION_RULE_ERROR`, `ADMISSION_RULE_INPUT` | An admission rule refused a step; the step's `rules` trace names the rule, clause, deny code and deciding write |
| `CONSUMPTION_CONFLICT`, `REPLAY_OR_CONFLICT` | One-use consumption or workflow claim conflicted |
| `RESERVED_ACCOUNTING_KEY`, `RESERVED_EVENT_ID`, `UNDECLARED_WORK_REFERENCE` | Kernel attempted a reserved operation; check the plugin contract |

Targets can also return their existing domain rejection codes, such as an
authorization failure. Infrastructure failures remain block failures rather
than being relabeled as ordinary cascade receipts.

## Governed map actions

Use explicit catalog leaves, not nested standalone presets:

| Selector | Purpose |
|---|---|
| `domain-actors-component` | Genesis-fixed actor authority and shared crypto-work owner |
| `governed-role-approvals` | Actor-signed proposal/vote lifecycle with bounded action staging |
| `authenticated-map-component` | Existing map decisions, authorization, consumption, and proofs |

The role leaf accepts `StagedActorCommandV1`: a separate canonical wrapper
containing the unchanged signed actor command and, only for PROPOSE, the action
bytes. A proposal stages at most 32,768 bytes. Approval passes the action and
proposal id to the map; the map recomputes the signed scoped hash. A mismatched
action rolls back the threshold-reaching vote and map write together, retains
the pending proposal/action, and keeps the signature-work charge.

The map offers `apply-basic-action` for evidence-free collections,
`apply-action` with an approval reference, and `apply-authorized` with the
existing complete signed authorization envelope. Selecting a different command
does not bypass collection authorization.

The initial actor leaf is deliberately genesis-fixed. It does not support
actor rotation or governance command derivation. Existing standalone governed
presets retain their governance routes. Plan deployment lifecycles accordingly;
do not represent this assembly as full standalone-preset feature parity.

## Receipts, proofs, and product boundaries

Query `composite/binding-receipt-v1/<source-message-id-hex>` for the canonical
receipt. It records source identity, acceptance/rejection, step ordinals,
events, condition results and rule traces;
[Read the receipt](bindings/01-first-workflow.md#read-the-receipt) explains each
position. Retrieve a state proof of its authenticated
workflow key and verify against caller-pinned chain identity and finality.
A dry-run receipt is an explanation, not a finality certificate or an L1 anchor.

Find the exact physical proof key with `bindings receipt-key <source-message-id-hex>`
or query `composite/binding-receipt-key-v1/<source-message-id-hex>` with empty
parameters. The query returns raw key bytes: the generic query response's
`payloadHex` is the key to pass to the state-proof endpoint. The workflow ID is
`event-bindings`; key derivation uses `CompositeStateKeys.workflowStateKey` with
that ID and the 32-byte source message ID. The key does not include a workflow
version or generation height. Discovering a key does not establish receipt
presence, authenticate its value, or prove finality.

Capability metadata exposes `declarative-event-bindings` with the
`yano-x-binding-graph-v1` schema. Studio can preview a locally imported manifest
as a graph; the preview does not authenticate the manifest or modify a document.
Authoring uses Studio's separate guided editor, which works on the document and
an authoring catalog, never on this metadata (see
[the Studio editor chapter](bindings/06-guided-editor.md)).
Operational counters describe the last local execution attempt, which may be
a candidate later discarded by the host. They are not finalized-state indexes
and never feed consensus decisions.

Derived commands are not signed or independently stored as finalized messages.
Consequently the existing ADR-047 signed-message attestation certificate format
does not apply to a derived document-trail command. The attestation recipe proves
the receipt and trail state; it does not fabricate a certificate-compatible
envelope. A separately versioned composite certificate remains future work.

DPP/feed recipes automate the existing approval-gated map action. They retain
the starter product's schemas and distinct-organization approval policies.
Existing list projections/portals that replay original map envelopes do not
automatically discover derived writes; exact known-key proofs are the qualified
read path. Feed aggregation remains off chain and independently recomputable,
not a new on-chain price oracle or Cardano publication.

## Evolution and operation

The complete IR, component configuration, quotas, topics, and generation heights
are included in the composite profile commitment. A local YAML edit does not
upgrade a running chain. Use the existing governed profile-epoch activation
workflow. Changed component configuration requires a new component generation;
changed bindings require a new workflow generation. Retained genesis identity
and historical receipts must remain intact.

See [upgrade and retained-chain preflight](DECLARATIVE_BINDINGS_UPGRADES.md)
before changing a stock bundle, application version, query catalog or default
setting. A governed epoch alone cannot make a new binary execute an old profile;
the candidate runtime must reproduce every profile required for startup/replay.
Use the [CLI authoring guide](DECLARATIVE_BINDINGS_CLI.md) for the governed
examples and multi-block dry-run continuation.

Generation changes do not migrate genesis-bound state. If a leaf's stored
genesis/configuration cannot change in place, allocate a new component instance
id and plan the application's explicit migration; a later generation height
alone does not make an incompatible stored genesis valid.

Use an exact published Yano Maven version with its matching ordinary JVM ZIP.
Optional machines must come through manifested plugin contributions; OrderedLog
remains the host's sole built-in exception. No optional classpath fallback or
source-checkout dependency is supported.
