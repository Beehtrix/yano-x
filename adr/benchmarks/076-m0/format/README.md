# ADR-076 r14 format POC: CBOR records in ZSTD chunks

The measurements behind ADR-076 §1.3a and D4's codec `cbor-zstd-v1`. M0's change sets and snapshots, written by the
M0 harness as Parquet, are re-encoded as D4's canonical CBOR records (`[height, entries]` per height; snapshot
`[key, value]`) and compressed in chunks, each chunk one ZSTD frame. macOS arm64, JDK 25.0.2, Python 3 with `pyarrow`,
`cbor2` and `zstandard` (libzstd 1.5.6), aircompressor-v3 3.17.

## Inputs

An M0 run directory holds the harness's files under `<run>/files/`:

| Run | Accounts | Heights | Payments | Change-set file | Snapshot file |
|---|---:|---:|---:|---|---|
| `runA-w10k` | 10,000 | 10,000 | 1,000,000 | `cs_10000-uncompressed.parquet` | — |
| `runB2-w100k-steady` | 100,000 | 1,000 | 100,000 | `cs_1000-uncompressed.parquet` | `snap_start-zstd-default.parquet` |
| `runC2-w1m-steady` | 1,000,000 | 1,000 | 100,000 | `cs_1000-uncompressed.parquet` | `snap_start-zstd-default.parquet` |

## Commands

```bash
# Parquet sizes of the same data, and CBOR + libzstd at 1, 4 and 16 MiB chunks and levels 3, 9 and 19
python3 -I poc.py runA-w10k cs_10000-uncompressed.parquet 1000000                        > runA-10k.txt
python3 -I poc.py runB2-w100k-steady cs_1000-uncompressed.parquet 100000 \
    snap_start-zstd-default.parquet 100000                                                > runB2-100k.txt
python3 -I poc.py runC2-w1m-steady cs_1000-uncompressed.parquet 100000 \
    snap_start-zstd-default.parquet 1000000                                               > runC2-1m.txt

# The same chunks written to files (4 and 16 MiB; snapshot 4 MiB), with libzstd's sizes and window logs
python3 -I dump.py runC2-w1m-steady cs_1000-uncompressed.parquet 100000 chunks \
    snap_start-zstd-default.parquet 1000000

# aircompressor-v3 on those files: the pure-Java compressor (its one level, 3), every frame decoded back and
# compared; native libzstd levels 3 and 9 only when aircompressor finds a native library
java -cp aircompressor-v3-3.17.jar AcMeasure.java chunks runC2-w1m-steady-cs-16m 100000 payment

# The pure-Java path round trips without loading any native library
java -cp aircompressor-v3-3.17.jar JavaOnly.java
```

## Results

Write records, bytes per payment (`run*.txt`; aircompressor from `AcMeasure`):

| | 10k accounts, 10,000 heights | 100k, 1,000 heights | 1M, 1,000 heights |
|---|---:|---:|---:|
| Raw canonical CBOR | 442.8 | 442.8 | 442.8 |
| Parquet ZSTD-3 (M1–M2 format) | 161.3 | 224.2 | 224.9 |
| CBOR, libzstd level 3, 4 or 16 MiB chunks | 196.5 | 196.4 | 197.3 |
| CBOR, libzstd level 9, 16 MiB chunks | 101.9 | 194.2 | 194.6 |
| **CBOR, aircompressor pure Java (level 3), 16 MiB chunks** | **196.5** | **196.5** | **197.4** |

Snapshots, bytes per account, 4 MiB chunks: at 1M accounts Parquet 236.7, libzstd level 3 195.4, level 9 191.8,
level 19 185.4, aircompressor 195.4; at 100k accounts Parquet 253.1, libzstd level 3 214.3.

- Level 19 takes 20–70× the time of levels 3 and 9 for at most 3 % fewer bytes.
- The 10k run repeats a small working set within a few MiB, which level 9's larger window finds; the reference loads
  (100k and 1M accounts) show no such effect, and no gain from a keys-then-values layout.
- The archive uses only the pure-Java compressor (D4, H6): +1.4 % against level 9 at the reference loads, and no
  native library.

The implementation's own measure is `StateHistorySealCostTest` in `framework/core` (write-record and compressed bytes
per payment of synthetic 1,000-payment blocks, through the sealer).
