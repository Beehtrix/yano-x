# ADR-073 M0: fixed-leader outage baseline (today's rule)

Measured on `origin/integ/payments-final` (71bc60519) plus the M0 harness, with
`./gradlew :framework:core:adr073OutageTest` (`FixedLeaderOutageTest`).

Setup: the in-process `EngineCluster` (RocksDB ledgers on local disk, macOS), continuous
load (every pool kept above 200 messages, 10 messages per block), base round timeout
`T = 5 s`, `block.interval-ms = 200`, `block.min-interval-ms = 0`. "Healthy" is 200
heights with the fixed proposer F up; "F down" is 60 s after F is stopped.

| Members | Threshold | Healthy (blocks/min) | F down (blocks/min) | Slowdown |
|---|---|---|---|---|
| 4 | 3 | 275.1 | 10.3 | 26.7x |
| 3 | 2 | 378.6 | 10.8 | 35.1x |

With F down, every height after the failure was proposed at view 1 by the member after
F (asserted for each height): every height pays one round timeout `T`. This is the
"today" column of ADR-073 §7.2.

Raw output (`framework/core/build/adr073/outage-baseline.txt`):

```
base-rule n=4 threshold=3 T=5000ms interval=200ms healthy=275.1 blocks/min down=10.3 blocks/min (heights 221..230 with F down)
base-rule n=3 threshold=2 T=5000ms interval=200ms healthy=378.6 blocks/min down=10.8 blocks/min (heights 221..230 with F down)
```
