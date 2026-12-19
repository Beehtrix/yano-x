# ADR-073 V1 drill

Blocks/min is the number of blocks in a window over the window's whole duration. A block belongs to the window of its timestamp (a re-proposed block keeps its origin timestamp). The last row ends at the tip recorded by the end phase.

| Window | Minutes | Blocks | Blocks/min | Messages | Origin proposers | Heights with a view > 0 |
|---|---:|---:|---:|---:|---|---:|
| healthy, F up | 10.0 | 560 | 56.0 | 2506 | 8a88e3dd:560 | 0 |
| F down, before the lagging restart | 29.0 | 1626 | 56.0 | 5663 | ca93ac17:1626 | 2 |
| F down, member d stopped and back | 5.0 | 240 | 48.0 | 947 | ca93ac17:240 | 1 |
| F down, after the member restart | 30.2 | 1732 | 57.4 | 6113 | ca93ac17:1732 | 2 |
| F down, whole outage | 65.2 | 3644 | 55.9 | 12916 | ca93ac17:3643, 8a88e3dd:1 | 6 |
| F back, until the hand-back block 5120 | 16.1 | 910 | 56.6 | 4282 | ca93ac17:910 | 0 |
| from the hand-back block 5120 to the end tip 5714 | 10.5 | 595 | 56.8 | 2739 | 8a88e3dd:595 | 0 |

## Heights with a view > 0

The origin timestamp is when the block was first built; a value recovered in a later view keeps it. The next block's timestamp bounds when the height committed.

| Height | Origin timestamp from F stop (s) | Next block from F stop (s) | Certified view | Origin proposer | Hand-back height |
|---:|---:|---:|---:|---|---|
| 567 | 13 | 14 | 1 | ca93ac17 | no |
| 1024 | 496 | 497 | 1 | ca93ac17 | yes |
| 2048 | 1595 | 1596 | 1 | ca93ac17 | yes |
| 2239 | 1803 | 1855 | 1 | ca93ac17 | no |
| 3072 | 2725 | 2726 | 1 | ca93ac17 | yes |
| 4096 | 3796 | 3797 | 1 | ca93ac17 | yes |

During the outage: 6 heights with a view > 0; 4 at hand-back heights; 2 elsewhere (heights 567, 2239).
Hand-back heights during the outage: 1024, 2048, 3072, 4096.

First hand-back height after F returned: 5120, view 0, proposer 8a88e3dd (F); the 594 heights after it up to the end tip were proposed by {'8a88e3dd': 594}.
