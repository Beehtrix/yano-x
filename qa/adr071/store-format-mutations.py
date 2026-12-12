#!/usr/bin/env python3
"""ADR-071 §7: stores written before the ADR-071 formats are refused at open. Each rule must be caught by a test when
it is removed.

Rules: the open, and the archive replay's source open, check the ledger format id; a new store (no block, no state
identity) is stamped with it; a store with blocks and no id is refused, not stamped; a store with another id is
refused.

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/store-format-mutations.py -PyanoVersion=... [other Gradle flags] > store-format-mutations.log

The recorded run is store-format-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

STORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppLedgerStore.java"
TESTS = ":framework:core:test --tests *AppLedgerFormatTest"

MUTATIONS = [
    ("§7", "the open does not check the ledger format", STORE,
     "            verifyLedgerFormat(path);\n",
     "",
     TESTS),
    ("§7", "a new store is not stamped", STORE,
     "                db.put(metaCf, options, KEY_LEDGER_FORMAT, LEDGER_FORMAT);",
     "                db.get(metaCf, KEY_LEDGER_FORMAT);",
     TESTS),
    ("§7", "a store with blocks and no format id is stamped instead of refused", STORE,
     "        if (retained == null && tipHeight() == 0 && getMeta(KEY_STATE_PROFILE) == null) {",
     "        if (retained == null) {",
     TESTS),
    ("§7", "a store with another format id is accepted", STORE,
     "        if (!Arrays.equals(retained, LEDGER_FORMAT)) {",
     "        if (retained == null) {",
     TESTS),
    ("§7", "the archive replay does not check its source's ledger format", STORE,
     "                    archive.checkLedgerFormat(path);\n",
     "",
     TESTS),
]

run(MUTATIONS)
