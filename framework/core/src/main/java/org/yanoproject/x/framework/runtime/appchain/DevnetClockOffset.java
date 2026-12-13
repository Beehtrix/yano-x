package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;

import java.util.Map;
import java.util.OptionalLong;
import java.util.function.LongSupplier;

/**
 * A test-only offset of the app-block clock, {@code yano.app-chain.consensus.devnet-clock-offset-ms} (ADR-059 M4a drill
 * F12; under {@code consensus.}, a namespace the runtime forwards, beside {@code consensus.round-timeout-ms}):
 * receipt retention prunes by app-block timestamps, and advancing a devnet's L1 time does not move them, so a drill
 * sets the same offset on every member and the next proposed block lands past the expiry. The proposer stamps blocks,
 * and every member checks their skew, with the offset clock, so members whose offsets differ reject each other's
 * blocks. It is refused on any L1 but a devnet (protocol magic {@value #DEVNET_PROTOCOL_MAGIC}) and under the standalone
 * operating profile, never enters chain identity or consensus settings, and once blocks carry offset timestamps every
 * member must keep the offset.
 */
final class DevnetClockOffset {
    static final String SETTING = "consensus.devnet-clock-offset-ms";
    /** The protocol magic of a Yano devnet and of Yaci DevKit; no public Cardano network uses it. */
    static final long DEVNET_PROTOCOL_MAGIC = 42;

    private DevnetClockOffset() {
    }

    /** The offset this node's settings ask for: empty when unset or zero; refused off a devnet or when malformed. */
    static OptionalLong from(Map<String, String> settings, long protocolMagic) {
        String value = settings.get(SETTING);
        if (value == null || value.isBlank()) {
            return OptionalLong.empty();
        }
        long offset;
        try {
            offset = Long.parseLong(value.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalStateException("yano.app-chain." + SETTING + " must be a whole number of milliseconds");
        }
        if (offset == 0) {
            return OptionalLong.empty();
        }
        if (AppLedgerOperatingProfile.from(settings) == AppLedgerOperatingProfile.STANDALONE) {
            // A standalone app ledger follows no L1, so its protocol magic says nothing about the network.
            throw new IllegalStateException("yano.app-chain." + SETTING + " is a devnet test setting: refused under"
                    + " the standalone operating profile, which follows no devnet L1");
        }
        if (protocolMagic != DEVNET_PROTOCOL_MAGIC) {
            throw new IllegalStateException("yano.app-chain." + SETTING + " is a devnet test setting: refused on an L1"
                    + " with protocol magic " + protocolMagic + " (devnet is " + DEVNET_PROTOCOL_MAGIC + ")");
        }
        return OptionalLong.of(offset);
    }

    /** The wall clock moved by {@code offsetMs}. */
    static LongSupplier clock(long offsetMs, LongSupplier wallClock) {
        return () -> Math.addExact(wallClock.getAsLong(), offsetMs);
    }
}
