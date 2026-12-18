"""Write the POC's chunk inputs (same records and chunking as poc-format/poc.py) to files, and print libzstd sizes
and window logs for comparison. Usage: dump.py <run-dir> <cs-file> <payments> <outdir> [snapshot-file accounts]"""
import sys, os
import pyarrow.parquet as pq, cbor2, zstandard as zs

def chunks_of(records, target):
    buf, out, size = [], [], 0
    for r in records:
        buf.append(r); size += len(r)
        if size >= target:
            out.append(b"".join(buf)); buf, size = [], 0
    if buf: out.append(b"".join(buf))
    return out

def emit(tag, ch, unit, n, outdir):
    d = os.path.join(outdir, tag); os.makedirs(d, exist_ok=True)
    for i, c in enumerate(ch):
        open(os.path.join(d, f"{i:05d}.bin"), "wb").write(c)
    for level in (3, 9):
        p = zs.ZstdCompressionParameters.from_level(level, source_size=len(ch[0]))
        total = sum(len(zs.ZstdCompressor(level=level).compress(c)) for c in ch)
        print(f"{tag} libzstd L{level} wlog={p.window_log}: {total/n:.1f} B/{unit}")

run, csfile, payments, outdir = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4]
files = os.path.join(run, "files")
t = pq.read_table(os.path.join(files, csfile), columns=["height", "ordinal", "key", "value"]).sort_by(
    [("height", "ascending"), ("ordinal", "ascending")])
H, K, V = t.column("height").to_pylist(), t.column("key").to_pylist(), t.column("value").to_pylist()
recs, cur, entries = [], None, []
for h, k, v in zip(H, K, V):
    if h != cur:
        if cur is not None: recs.append(cbor2.dumps([cur, entries], canonical=True))
        cur, entries = h, []
    entries.append([k, v])
recs.append(cbor2.dumps([cur, entries], canonical=True))
name = os.path.basename(run.rstrip("/"))
for mib in (4, 16):
    emit(f"{name}-cs-{mib}m", chunks_of(recs, mib << 20), "payment", payments, outdir)
if len(sys.argv) > 5:
    s = pq.read_table(os.path.join(files, sys.argv[5])).sort_by([("key", "ascending")])
    srecs = [cbor2.dumps([k, v], canonical=True) for k, v in zip(s.column("key").to_pylist(), s.column("value").to_pylist())]
    emit(f"{name}-snap-4m", chunks_of(srecs, 4 << 20), "account", int(sys.argv[6]), outdir)
