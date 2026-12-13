#!/usr/bin/env python3
"""ADR-073 V1 report.

Usage: v1-report.py <out-dir> <fixed proposer F, public key hex>

Reads <out-dir>/blocks.txt (height, timestamp ms, certified view, proposer prefix, messages per line) and
<out-dir>/phases.txt (epoch seconds and a label per line), both written by v1-fixed-proposer-outage.sh, and prints a
Markdown summary. Exits non-zero when the input is incomplete (heights not consecutive from 1, a row without an
explicit view) or when F did not take leadership back at view 0 at the first hand-back height after it returned.
"""
import collections
import re
import sys

K = 1024


def fail(message):
    print(f"v1-report: {message}", file=sys.stderr)
    sys.exit(1)


out, f_key = sys.argv[1], sys.argv[2]
f_prefix = f_key[:8].lower()

blocks = []
for number, line in enumerate(open(f"{out}/blocks.txt"), start=1):
    fields = line.split()
    if len(fields) != 5 or not all(re.fullmatch(r"\d+", field) for field in (fields[0], fields[1], fields[2], fields[4])):
        fail(f"blocks.txt line {number} is incomplete or has no explicit view: {line.strip()!r}")
    height, ts, view, proposer, msgs = fields
    if int(height) != number:
        fail(f"blocks.txt line {number} holds height {height}: heights must be consecutive from 1")
    blocks.append((int(height), int(ts) / 1000.0, int(view), proposer, int(msgs)))

phases, tips = {}, {}
for line in open(f"{out}/phases.txt"):
    t, label = line.split(maxsplit=1)
    key = label.split()[0]
    if key not in phases:
        phases[key] = float(t)
        match = re.search(r"tip=(\d+)", label)
        if match:
            tips[key] = int(match.group(1))
for key in ("healthy", "stop-F", "restart-lagging", "restart-F", "end"):
    if key not in phases:
        fail(f"phases.txt has no {key} phase")
end_tip = tips["end"]

back = phases["restart-F"]
hand_back = next((b for b in blocks if b[1] >= back and b[0] % K == 0), None)
if hand_back is None:
    fail("no hand-back height after F returned")
if hand_back[2] != 0 or hand_back[3] != f_prefix:
    fail(f"hand-back height {hand_back[0]} is view {hand_back[2]} by {hand_back[3]}, not view 0 by F")


def by_time(start, end):
    return [b for b in blocks if start <= b[1] < end and b[0] <= end_tip]


# (label, start s, end s, blocks): blocks/min is the block count over the whole window.
lag = phases["restart-lagging"]
rows = [
    ("healthy, F up", phases["healthy"], phases["stop-F"]),
    ("F down, before the lagging restart", phases["stop-F"] + 60, lag),
    ("F down, member d stopped and back", lag, lag + 300),
    ("F down, after the member restart", lag + 300, back),
    ("F down, whole outage", phases["stop-F"], back),
    (f"F back, until the hand-back block {hand_back[0]}", back, hand_back[1]),
]
rows = [(name, start, end, by_time(start, end)) for name, start, end in rows]
after = [b for b in blocks if hand_back[0] <= b[0] <= end_tip]
rows.append((f"from the hand-back block {hand_back[0]} to the end tip {end_tip}", hand_back[1], phases["end"], after))

print("# ADR-073 V1 drill\n")
print("Blocks/min is the number of blocks in a window over the window's whole duration. A block belongs to the window "
      "of its timestamp (a re-proposed block keeps its origin timestamp). The last row ends at the tip recorded "
      "by the end phase.\n")
print("| Window | Minutes | Blocks | Blocks/min | Messages | Origin proposers | Heights with a view > 0 |")
print("|---|---:|---:|---:|---:|---|---:|")
for name, start, end, bs in rows:
    minutes = (end - start) / 60
    props = collections.Counter(b[3] for b in bs)
    print(f"| {name} | {minutes:.1f} | {len(bs)} | {len(bs) / minutes:.1f} | {sum(b[4] for b in bs)} | "
          f"{', '.join(f'{p}:{n}' for p, n in props.most_common())} | {sum(1 for b in bs if b[2] > 0)} |")

stop = phases["stop-F"]
following = {b[0]: b for b in blocks}
print("\n## Heights with a view > 0\n")
print("The origin timestamp is when the block was first built; a value recovered in a later view keeps it. "
      "The next block's timestamp bounds when the height committed.\n")
print("| Height | Origin timestamp from F stop (s) | Next block from F stop (s) | Certified view | Origin proposer "
      "| Hand-back height |")
print("|---:|---:|---:|---:|---|---|")
changed = [b for b in blocks if b[2] > 0 and b[0] <= end_tip]
for b in changed:
    nxt = following.get(b[0] + 1)
    print(f"| {b[0]} | {b[1] - stop:.0f} | {(nxt[1] - stop) if nxt else float('nan'):.0f} | {b[2]} | {b[3]} | "
          f"{'yes' if b[0] % K == 0 else 'no'} |")
outage = [b for b in changed if stop <= b[1] < back]
hb = [b for b in outage if b[0] % K == 0]
other = [b for b in outage if b[0] % K != 0]
print(f"\nDuring the outage: {len(outage)} heights with a view > 0; {len(hb)} at hand-back heights; "
      f"{len(other)} elsewhere (heights {', '.join(str(b[0]) for b in other) or 'none'}).")
hand_back_heights = [b[0] for b in blocks if stop <= b[1] < back and b[0] % K == 0]
print(f"Hand-back heights during the outage: {', '.join(map(str, hand_back_heights)) or 'none'}.")

nxt = [b for b in blocks if hand_back[0] < b[0] <= end_tip]
print(f"\nFirst hand-back height after F returned: {hand_back[0]}, view {hand_back[2]}, proposer {hand_back[3]} (F); "
      f"the {len(nxt)} heights after it up to the end tip were proposed by {dict(collections.Counter(b[3] for b in nxt))}.")
