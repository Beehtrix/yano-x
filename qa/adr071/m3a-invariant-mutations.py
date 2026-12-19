#!/usr/bin/env python3
"""ADR-071 M3a: each envelope-rule test must fail when its rule is removed (I6, I12, I13; T7, T8, T12).

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m3a-invariant-mutations.py -PyanoVersion=... [other Gradle flags] > m3a-invariant-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.

Not listed: the iterator status check in the dedupe prune (a RocksDB iterator error cannot be injected from a test)
and the generation lease around the ingress tip read (a stop racing a read is not reproducible deterministically).
Also not listed: the leader's own E1/E2 check before it re-proposes a prepared value. That value was judged by the same
rules, at the same tip and the same timestamp, when it was first voted, so removing the leader-side check changes no
verdict; the follower's re-proposal check is mutated below.
The recorded run is m3a-invariant-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

CORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/"
EXPIRY = CORE + "EnvelopeExpiry.java"
ENGINE = CORE + "AppChainEngine.java"
STORE = CORE + "AppLedgerStore.java"
RUNTIME = CORE + "AppLedgerRuntime.java"
PROFILE = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/AppChainConsensusProfile.java"
COMMITMENT = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/AppChainConsensusProfileCommitment.java"
CONFIG = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/AppChainConfig.java"
MANAGER = CORE + "AppLedgerManager.java"
GLOBALS = "framework/rest/src/main/java/org/yanoproject/x/framework/rest/AppChainGlobals.java"

UNIT = ":framework:core:test --tests *EnvelopeExpiryTest"
ENGINE_TESTS = ":framework:core:test --tests *EnvelopeExpiryEngineTest"
INGRESS = ":framework:core:test --tests *EnvelopeExpiryIngressTest"
PROFILE_TEST = ":framework:api:test --tests *AppChainConsensusProfileCommitmentTest"
CONFIG_TEST = ":framework:config:test --tests *AppChainConfigParserTest"
GLOBALS_TEST = ":framework:rest:test --tests *AppChainGlobalsTest"
SHORT_TTL_CLUSTER = (":framework:cardano:integrationTest --tests "
                     "*AppChainIdleViewIntegrationTest.shortTtlChainReachesQuorumAndCarriesLocalSubmissions")

MUTATIONS = [
    # E1 itself (T7)
    ("I12", "E1 lower bound removed: an expired envelope is admitted", EXPIRY,
     "        if (expiresAt < ts) {\n            return Verdict.EXPIRED;\n        }\n", "", UNIT + " " + ENGINE_TESTS),
    ("I12", "E1 lower bound off by one: expiresAt = ts refused", EXPIRY,
     "        if (expiresAt < ts) {\n", "        if (expiresAt <= ts) {\n", UNIT + " " + ENGINE_TESTS),
    ("I12", "E1 upper bound removed: max-ttl-seconds not enforced", EXPIRY,
     "        return expiresAt - ts <= maxTtlSeconds ? Verdict.ADMITTED : Verdict.TOO_FAR;",
     "        return Verdict.ADMITTED;", UNIT + " " + ENGINE_TESTS),
    ("I12", "E1 compared in milliseconds-times-1000 arithmetic (overflows)", EXPIRY,
     "        return expiresAt - ts <= maxTtlSeconds ? Verdict.ADMITTED : Verdict.TOO_FAR;",
     "        return expiresAt * 1000 - blockTimestampMs <= maxTtlSeconds * 1000 ? Verdict.ADMITTED : Verdict.TOO_FAR;",
     UNIT),
    ("I12", "expiresAt = 0 admitted in block second 0", EXPIRY,
     "        if (expiresAt == 0) {\n            return Verdict.EXPIRED;\n        }\n", "", UNIT),
    ("I12", "durable topics are not exempt", EXPIRY,
     "        if (durable(message.getTopic())) {\n            return Verdict.ADMITTED;\n        }\n", "", UNIT),
    # E1 in every path (T7, I12)
    ("I12", "E1 not applied on the validation paths (fresh votes, re-proposals, catch-up)", ENGINE,
     "            if (!EnvelopeExpiry.admits(message, block.timestamp(), maxTtlSeconds)) {",
     "            if (false) {", ENGINE_TESTS),
    ("I12", "an envelope too far ahead takes a candidate slot", ENGINE,
     "                blockBytes, message -> !awaitsMembership(message, candidateHeight)\n"
     "                        && EnvelopeExpiry.judge(message, blockTime, maxTtlSeconds) != EnvelopeExpiry.Verdict.TOO_FAR);",
     "                blockBytes, message -> !awaitsMembership(message, candidateHeight));", ENGINE_TESTS),
    ("I12", "the builder ignores E1 (selects envelopes expired or too far at the candidate's time)", ENGINE,
     "                    && expiry == EnvelopeExpiry.Verdict.ADMITTED\n", "", ENGINE_TESTS),
    # I6: the rule reads header fields, never a clock
    ("I6", "validation judges E1 at the wall clock, not the block's timestamp", ENGINE,
     "            if (!EnvelopeExpiry.admits(message, block.timestamp(), maxTtlSeconds)) {",
     "            if (!EnvelopeExpiry.admits(message, wallClock.getAsLong(), maxTtlSeconds)) {", ENGINE_TESTS),
    ("I6", "the builder judges E1 at its own clock, not the candidate's timestamp", ENGINE,
     "            EnvelopeExpiry.Verdict expiry = EnvelopeExpiry.judge(m, blockTime, maxTtlSeconds);",
     "            EnvelopeExpiry.Verdict expiry = EnvelopeExpiry.judge(m, wallClock.getAsLong(), maxTtlSeconds);",
     ENGINE_TESTS),
    # E2 (T8)
    ("I12", "E2 check removed: a finalized id may be carried again", ENGINE,
     "            if (ledger.envelopeIdRetained(message.getMessageId())) {\n                log.warn(\"{} replays",
     "            if (false) {\n                log.warn(\"{} replays", ENGINE_TESTS),
    ("I12", "E2 retention cut at ts >= expiresAt (the T8 boundary)", STORE,
     "                if (expiresAt >= ts) {\n                    break;", "                if (expiresAt > ts) {\n                    break;",
     ENGINE_TESTS),
    ("I12", "E2 retention cut with a skew term (drops ids 1 s early)", STORE,
     "        long ts = EnvelopeExpiry.blockSeconds(block.timestamp());\n        try (RocksIterator",
     "        long ts = EnvelopeExpiry.blockSeconds(block.timestamp()) + 1;\n        try (RocksIterator", ENGINE_TESTS),
    ("I12", "E2 set never pruned (unbounded: equals the id -> height index)", STORE,
     "                batch.delete(envelopeDedupeCf, dedupeIdKey(messageId));\n", "", ENGINE_TESTS),
    ("I12", "finalized ids are not added to the dedupe set", STORE,
     "            stageEnvelopeDedupe(batch, block);\n", "", ENGINE_TESTS),
    # I13: the set survives restart and travels with snapshots
    ("I13", "the dedupe set does not survive a reopen or snapshot restore", STORE,
     "            this.envelopeDedupeCf = cfHandles.get(21);\n",
     "            this.envelopeDedupeCf = cfHandles.get(21);\n"
     "            try {\n"
     "                db.deleteRange(envelopeDedupeCf, new byte[]{0}, new byte[]{2});\n"
     "            } catch (RocksDBException cleared) {\n"
     "                throw new IllegalStateException(cleared);\n"
     "            }\n", ENGINE_TESTS),
    # Ingress and configuration (T7)
    ("T7", "ingress accepts expiresAt = 0 on a non-durable topic", RUNTIME,
     "        if (message.getExpiresAt() == 0) {\n            return \"expiresAt 0", "        if (false) {\n            return \"expiresAt 0",
     INGRESS),
    ("T7", "an internal producer may emit expiresAt = 0", RUNTIME,
     "        if (expiresAt == 0 && !EnvelopeExpiry.durable(topic)) {", "        if (false) {", INGRESS),
    ("T7", "the consensus profile accepts max-ttl-seconds <= 0", PROFILE,
     "        if (maxTtlSeconds <= 0) {\n            throw new IllegalArgumentException(\"maxTtlSeconds must be positive\");",
     "        if (false) {\n            throw new IllegalArgumentException(\"maxTtlSeconds must be positive\");", PROFILE_TEST),
    ("T7", "max-ttl-seconds is not in the committed profile bytes", COMMITMENT,
     "        out.putLong(profile.maxTtlSeconds());\n", "        out.putLong(AppChainConfig.DEFAULT_MAX_TTL_SECONDS);\n",
     PROFILE_TEST),
    ("T7", "configuration falls back to the default for max-ttl-seconds <= 0", CONFIG,
     "            throw new IllegalArgumentException(\"max-ttl-seconds must be > 0",
     "            maxTtlSeconds = DEFAULT_MAX_TTL_SECONDS; if (false) throw new IllegalArgumentException(\"max-ttl-seconds must be > 0",
     CONFIG_TEST),
    ("T7", "default-ttl-seconds may exceed max-ttl-seconds (own messages never carried)", CONFIG,
     "        if (defaultTtlSeconds > maxTtlSeconds)\n", "        if (false)\n", CONFIG_TEST),
    ("T7", "configuration accepts a max-ttl-seconds at or below the forward skew", CONFIG,
     "        if (maxTtlSeconds <= Math.ceilDiv(forwardSkewMs, 1_000L))\n", "        if (false)\n", CONFIG_TEST),
    ("T7", "local TTLs are stamped without the forward-skew headroom", RUNTIME,
     "        return stampingClock.getAsLong() / 1000 + Math.min(ttlSeconds, localTtlCapSeconds());",
     "        return stampingClock.getAsLong() / 1000 + ttlSeconds;", SHORT_TTL_CLUSTER),
    ("T7", "the local cap ignores the forward skew", RUNTIME,
     "        return Math.max(1L, config.maxTtlSeconds() - skewSeconds);",
     "        return Math.max(1L, config.maxTtlSeconds());", INGRESS),
    ("T7", "ingress admits an envelope that expired before the tip", RUNTIME,
     "        if (!AppChainSystemTopics.isDiffusionOnly(topic) && message.getExpiresAt() < committedTipSeconds()) {",
     "        if (false) {", INGRESS),
    ("T7", "a local submission that expires before the tip is pooled", RUNTIME,
     "                    && expiresAt < committedTipSecondsWithinGeneration()) {",
     "                    && false) {", INGRESS),
    ("T7", "shared ingress adds max-ttl-seconds to now (overflows)", MANAGER,
     "        if (message.getExpiresAt() - now > config.maxTtlSeconds()) {",
     "        if (message.getExpiresAt() > now + config.maxTtlSeconds()) {", INGRESS),
    ("T7", "the default TTL is projected when not configured", GLOBALS,
     "        appChainDefaultTtlSeconds.ifPresent(v -> globals.put(AppChainPropertyKeys.DEFAULT_TTL_SECONDS, v));",
     "        globals.put(AppChainPropertyKeys.DEFAULT_TTL_SECONDS, appChainDefaultTtlSeconds.orElse(600L));",
     GLOBALS_TEST),
]


if __name__ == "__main__":
    run(MUTATIONS)
