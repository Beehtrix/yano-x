"""POC: archive write records as CBOR records in ZSTD-compressed chunks vs Parquet (same data).
Usage: python3 -I poc.py <run-dir> <cs-file> <payments> [snapshot-file accounts]"""
import sys, os, time
import pyarrow.parquet as pq, cbor2, zstandard as zs

def chunks_of(records, target):
    buf, out = [], []
    size = 0
    for r in records:
        buf.append(r); size += len(r)
        if size >= target:
            out.append(b"".join(buf)); buf, size = [], 0
    if buf: out.append(b"".join(buf))
    return out

def compress(chunks, level):
    c = zs.ZstdCompressor(level=level)
    t = time.time(); total = sum(len(c.compress(ch)) for ch in chunks); dt = time.time() - t
    return total, dt

run, csfile, payments = sys.argv[1], sys.argv[2], int(sys.argv[3])
t = pq.read_table(os.path.join(run, "files", csfile), columns=["height", "ordinal", "key", "value"]).sort_by([("height", "ascending"), ("ordinal", "ascending")])
H, K, V = t.column("height").to_pylist(), t.column("key").to_pylist(), t.column("value").to_pylist()
# one CBOR record per height: [height, [[key, value|null], ...]]  (canonical, deterministic)
recs, cur, entries = [], None, []
for h, k, v in zip(H, K, V):
    if h != cur:
        if cur is not None: recs.append(cbor2.dumps([cur, entries], canonical=True))
        cur, entries = h, []
    entries.append([k, v])
recs.append(cbor2.dumps([cur, entries], canonical=True))
raw = sum(len(r) for r in recs)
print(f"\n## {run} {csfile}: {len(H):,} entries, {len(recs):,} heights, {payments:,} payments; raw CBOR {raw/payments:.1f} B/payment")
files = os.path.join(run, "files")
for name in sorted(os.listdir(files)):
    if name.startswith(csfile.split("-")[0] + "-") and name.endswith(".parquet") and "uncompressed" not in name:
        print(f"  parquet {name:32s} {os.path.getsize(os.path.join(files, name))/payments:7.1f} B/payment")
for target in (1 << 20, 4 << 20, 16 << 20):
    ch = chunks_of(recs, target)
    for level in (3, 9, 19):
        total, dt = compress(ch, level)
        print(f"  cbor+zstd chunk {target>>20:2d} MiB level {level:2d}: {total/payments:7.1f} B/payment  ({raw/total:.2f}x, {dt:.1f}s)")
# light columnar variant: within each 4 MiB chunk, keys then values (still one simple file)
def split(recs):
    out = []
    for r in recs:
        h, es = cbor2.loads(r)
        out.append((cbor2.dumps([h, [e[0] for e in es]], canonical=True), cbor2.dumps([e[1] for e in es], canonical=True)))
    return out
sp = split(recs)
chs, buf_k, buf_v, size = [], [], [], 0
for k, v in sp:
    buf_k.append(k); buf_v.append(v); size += len(k) + len(v)
    if size >= 4 << 20:
        chs.append(b"".join(buf_k) + b"".join(buf_v)); buf_k, buf_v, size = [], [], 0
if buf_k: chs.append(b"".join(buf_k) + b"".join(buf_v))
for level in (3, 19):
    total, dt = compress(chs, level)
    print(f"  cbor+zstd 4 MiB keys-then-values level {level:2d}: {total/payments:7.1f} B/payment")

if len(sys.argv) > 4:
    sfile, accounts = sys.argv[4], int(sys.argv[5])
    s = pq.read_table(os.path.join(files, sfile)).sort_by([("key", "ascending")])
    srecs = [cbor2.dumps([k, v], canonical=True) for k, v in zip(s.column("key").to_pylist(), s.column("value").to_pylist())]
    sraw = sum(map(len, srecs))
    print(f"\n## snapshot {sfile}: {len(srecs):,} entries, {accounts:,} accounts; raw CBOR {sraw/accounts:.1f} B/account")
    for name in sorted(os.listdir(files)):
        if name.startswith(sfile.split("-")[0]) and name.endswith(".parquet"):
            print(f"  parquet {name:32s} {os.path.getsize(os.path.join(files, name))/accounts:7.1f} B/account")
    ch = chunks_of(srecs, 4 << 20)
    for level in (3, 9, 19):
        total, dt = compress(ch, level)
        print(f"  cbor+zstd chunk  4 MiB level {level:2d}: {total/accounts:7.1f} B/account  ({dt:.1f}s)")
