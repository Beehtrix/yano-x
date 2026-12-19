# ADR-073 M1 T3: fixed proposer down for more than 3K heights (sticky view)

Measured on `feat/adr-073-m1-rule` with `./gradlew :framework:core:adr073OutageTest`
(`FixedLeaderOutageTest`), same setup as the M0 baseline (`m0-baseline.md`): the
in-process `EngineCluster` (RocksDB ledgers on local disk, macOS), continuous load (every
pool kept above 200 messages), `T = 5 s`, `block.interval-ms = 200`,
`block.min-interval-ms = 0`, the protocol hand-back interval `K = 1024`. "Healthy" is 200
heights with F up; "F down" is every height from the first one after F stops to past the
third hand-back height after it (heights 221..3974).

| Members | Threshold | Healthy (blocks/min) | F down, M0 rule (blocks/min) | F down, sticky view (blocks/min) | View changes with F down |
|---|---|---|---|---|---|
| 4 | 3 | 305.3 | 10.3 | 357.8 | 4 |
| 3 | 2 | 362.7 | 10.8 | 542.2 | 4 |

The test asserts, for every height with F down: the proposer is B (the member after F),
the view is 0 except at the first height after the failure and at each hand-back height
(1024, 2048, 3072), where it is 1; so the view changes are one at the failure plus one per
hand-back height. A sampler asserted that members at the same open height and view always
named the same leader (no disagreement over the run).

The F-down rate is above the healthy rate because the in-process cluster then has one
member fewer to sign, store and verify each block; on this machine that cost is larger
than the network latency it stands for. The comparison that matters is the F-down column:
one round timeout per `K` heights instead of one per height.

Raw output (`framework/core/build/adr073/outage.txt`):

```
sticky-view n=4 threshold=3 T=5000ms interval=200ms K=1024 healthy=305.3 blocks/min down=357.8 blocks/min (heights 221..3974 with F down, 4 view changes)
sticky-view n=3 threshold=2 T=5000ms interval=200ms K=1024 healthy=362.7 blocks/min down=542.2 blocks/min (heights 221..3974 with F down, 4 view changes)
```
