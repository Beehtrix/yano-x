# ADR-073 V2: redeploy rehearsal on DevKit

Script: `qa/adr073/drill/v2-redeploy-rehearsal.sh`. Run 2026-12-12 on one laptop (Apple M4 Max, OpenJDK 25.0.2),
L1 Yaci DevKit `bloxbean/yaci-cli:0.12.0` (already running, read only: the drill copies its genesis files and follows
it as an L1 client). Nodes on HTTP 7600-7603 and N2N 13900-13903, fixed public test keys, chain `adr073-v2`.

| Build | Commit | ZIP sha256 (prefix) |
|---|---|---|
| Base | `71bc60519` (`integ/payments-final`) | `6d5a578b36d12cb6` |
| New | `186b880a1`, an earlier commit of #204 (head `2f97afd33`) | `b2bcb20ba297cf30` |

From `186b880a1` to the #204 head `2f97afd33` the commits change tests, test fixtures, examples and docs; the
one main-source change is `StateMachineConformance`, the conformance test harness, which no node runs. V1
(`m2-v1-outage.md`) ran on the head build.

The drill scripts were hardened after this run (review of #207): an empty run directory with its own PID file,
reaped node processes, refusal checks that require the base tips (>= 1, and 0 on both members) and the specific
refusal (`at tip N` with `marker does not match`; `at tip 0` with `vote_lock_env_1`), and a catch-up check that waits
for a new block after the late member is up and compares 64-hex state roots at that height. The first run below used
the earlier script; the rerun used the hardened one.

## Result: PASS (4 of 4)

| Check | Result |
|---|---|
| The new build refuses a base-build store at tip >= 1 | PASS. Base chain (a, b, c, threshold 2) committed to tip 7-8 and stopped. Node a on the new build: `retained consensus profile is incompatible at tip 8: marker does not match effective local profile (expected=bc284e19…, observed=malformed(65 bytes))` |
| The new build refuses a base-build store at tip 0 with height-1 records | PASS. Base chain (a, b, c, threshold 3), only a and b started, one message: no commit (tip 0). Node b on the new build: `incompatible at tip 0: retained height-1 consensus records were written under another consensus context [vote_lock_env_1, consensus_locked_value_1, consensus_timeout_1_1_8139…] (expected=bc284e19…, observed=absent)` |
| The chain redeployed fresh on the new build commits | PASS. Members a-d, threshold 3, a, b, c started: tip 20 after 20 messages, every block proposed by F (`8a88e3dd`) |
| A new member catches up from genesis | PASS. Node d started later from an empty store: tip 21 of 21, state root `e2865610…` equal to node a's |

Both refusals stop the node at startup with the operator instruction "Start with a fresh app-chain ledger."

Raw output: `m2-evidence/v2/` (`verdicts.txt`, `summary.txt`).

## Rerun with the hardened script: PASS (4 of 4)

Run 2026-12-12 13:20-13:24 on the same DevKit and ports, with the new build at #204 head `2f97afd33` (ZIP sha256
prefix `1f8b20791261dbb9`, the build of V1) and the same base build.

| Check | Result |
|---|---|
| The new build refuses a base-build store at tip >= 1 | PASS. Base tip 9; `incompatible at tip 9: marker does not match effective local profile (expected=bc284e19…, observed=malformed(65 bytes))` |
| The new build refuses a base-build store at tip 0 with height-1 records | PASS. Base tips a = 0 and b = 0; `incompatible at tip 0: retained height-1 consensus records were written under another consensus context [vote_lock_env_1, consensus_locked_value_1, consensus_timeout_1_1_8139…]` |
| The chain redeployed fresh on the new build commits | PASS. Tip 19, every block proposed by F (`8a88e3dd`) |
| A new member catches up from genesis | PASS. After d was up, a committed a new block (20 past 19); d reached 20, state root at 20 `68a90bc6…` on both |

Raw output: `m2-evidence/v2-rerun/` (`verdicts.txt`, `summary.txt`).
