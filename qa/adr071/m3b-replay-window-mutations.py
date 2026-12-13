#!/usr/bin/env python3
"""ADR-071 M3b: each replay-window test must fail when its rule is removed (I5; T9, T24).

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m3b-replay-window-mutations.py -PyanoVersion=... [other Gradle flags] > m3b-replay-window-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m3b-replay-window-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

WINDOW = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/replay/ReplayWindow.java"

T9 = ":framework:api:test --tests *ReplayWindowTest"
T24 = ":framework:api:test --tests *ReplayWindowFanOutTest"
DIGEST = ":state-machines:stdlib-contracts:test --tests *ReplayWindowStatementIdTest"

MUTATIONS = [
    # I5: the two safety rules
    ("I5", "an expired statement is admitted", WINDOW,
     "        if (expiry < now) {\n            return Admission.EXPIRED;\n        }\n", "", T9 + " " + DIGEST),
    ("I5", "expiry = now - 1 is admitted (off by one)", WINDOW,
     "        if (expiry < now) {\n            return Admission.EXPIRED;",
     "        if (expiry < now - 1) {\n            return Admission.EXPIRED;", T9),
    ("I5", "insert skips the expiry and span bounds", WINDOW,
     "            Admission bound = bound(expiry, now);\n            if (bound != null) {",
     "            Admission bound = bound(expiry, now);\n            if (false) {", T9),
    ("I5", "the read-only check skips the expiry and span bounds", WINDOW,
     "        Admission bound = bound(expiry, now);\n        if (bound != null) {",
     "        Admission bound = bound(expiry, now);\n        if (false) {", T9 + " " + DIGEST),
    # maxSpan / TOO_FAR
    ("T9", "maxSpan is not enforced (TOO_FAR never returned)", WINDOW,
     "        return expiry - now > maxSpan ? Admission.TOO_FAR : null;", "        return null;", T9),
    ("T9", "the span bound adds maxSpan to now (overflows)", WINDOW,
     "        return expiry - now > maxSpan ? Admission.TOO_FAR : null;",
     "        return expiry > now + maxSpan ? Admission.TOO_FAR : null;", T9),
    ("T9", "the span bound refuses expiry = now + maxSpan (off by one)", WINDOW,
     "        return expiry - now > maxSpan ? Admission.TOO_FAR : null;",
     "        return expiry - now >= maxSpan ? Admission.TOO_FAR : null;", T9),
    ("T9", "a window accepts maxSpan <= 0", WINDOW,
     "        if (maxSpan <= 0) {", "        if (false) {", T9),
    # deterministic buckets
    ("T9", "bucket ids keep insertion order", WINDOW,
     "                ids.sort(Arrays::compareUnsigned);\n", "", T9),
    ("T9", "bucket ids are sorted as signed bytes", WINDOW,
     "                ids.sort(Arrays::compareUnsigned);", "                ids.sort(Arrays::compare);", T9),
    ("I5", "the sweep deletes a bucket whose maxExpiry equals now", WINDOW,
     "                if (bucket.maxExpiry() >= now) {", "                if (bucket.maxExpiry() > now) {", T9),
    ("I5", "the sweep ignores maxExpiry", WINDOW,
     "                if (bucket.maxExpiry() >= now) {", "                if (false) {", T9 + " " + T24),
    ("I5", "insert ignores a marker from an earlier insert", WINDOW,
     "            if (state.get(key).isPresent()) {\n                return Admission.REPLAYED;",
     "            if (false) {\n                return Admission.REPLAYED;", T9 + " " + DIGEST),
    ("I5", "the read-only check ignores the marker", WINDOW,
     "        return state.get(key).isPresent() ? Admission.REPLAYED : Admission.ADMITTED;",
     "        return Admission.ADMITTED;", T9 + " " + DIGEST),
    ("T9", "TIME_MS and HEIGHT read the wrong header field", WINDOW,
     "            return this == TIME_MS ? blockTimestampMs : blockHeight;",
     "            return this == TIME_MS ? blockHeight : blockTimestampMs;", T9),
    # T9: budget, resumable offset, dense buckets
    ("T9", "the budget ignores ids inserted in this block", WINDOW,
     "Math.max(MIN_SWEEP_BUDGET, 2L * inserted.size())", "MIN_SWEEP_BUDGET", T9 + " " + T24),
    ("T9", "the budget has no floor of 64", WINDOW,
     "Math.max(MIN_SWEEP_BUDGET, 2L * inserted.size())", "2L * inserted.size()", T9),
    ("T9", "a partial sweep restarts its bucket instead of resuming", WINDOW,
     "            Meta after = new Meta(head, offset, tail);",
     "            Meta after = new Meta(head, 0, tail);", T9),
    ("T9", "a partially swept bucket is deleted", WINDOW,
     "                if (offset == ids.size()) {", "                if (true) {", T9),
    ("T9", "markers are not deleted by the sweep", WINDOW,
     "                    state.delete(markerKey(ids.get((int) offset)));\n", "", T9 + " " + T24),
    ("T9", "a block that inserts nothing still writes a bucket", WINDOW,
     "            if (!inserted.isEmpty()) {", "            if (true) {", T9),
    ("T9", "the meta is never written", WINDOW,
     "            if (!after.equals(before)) {", "            if (false) {", T9 + " " + T24),
]


if __name__ == "__main__":
    run(MUTATIONS)
