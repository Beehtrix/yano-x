package org.yanoproject.x.framework.runtime.appchain;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * The state history archive's node-local settings (ADR-076 D3, D4): restart-required, never part of consensus
 * identity. They bound the queue of captured write records ({@code app_state_changes}) and name the directory the
 * sealed archive is written to.
 *
 * @param queueMaxBytes  the queue bound: a record is admitted only if the queued bytes plus its size stay within it
 * @param minFreeBytes   the free space the ledger volume keeps besides an admitted record
 * @param maxRecordBytes the largest write record captured; a larger one is not captured
 * @param dir            the archive directory; empty for {@code <ledger path>-history}
 */
record StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir) {
    static final String QUEUE_MAX_MB = "storage.history.queue-max-mb";
    static final String MIN_FREE_MB = "storage.history.min-free-mb";
    static final String MAX_RECORD_MB = "storage.history.max-record-mb";
    static final String DIR = "storage.history.dir";
    static final long DEFAULT_QUEUE_MAX_MB = 16_384;
    static final long DEFAULT_MIN_FREE_MB = 4_096;
    static final long DEFAULT_MAX_RECORD_MB = 64;
    static final StateHistorySettings DEFAULTS = new StateHistorySettings(
            mib(DEFAULT_QUEUE_MAX_MB), mib(DEFAULT_MIN_FREE_MB), mib(DEFAULT_MAX_RECORD_MB), Optional.empty());

    StateHistorySettings {
        if (queueMaxBytes <= 0 || minFreeBytes < 0 || maxRecordBytes <= 0) {
            throw new IllegalArgumentException("state history bounds must be positive");
        }
        if (queueMaxBytes < maxRecordBytes) {
            throw new IllegalArgumentException(QUEUE_MAX_MB + " must be at least " + MAX_RECORD_MB);
        }
        dir = dir.map(String::trim).filter(value -> !value.isEmpty());
    }

    static StateHistorySettings from(Map<String, String> settings) {
        return new StateHistorySettings(
                mib(parse(settings, QUEUE_MAX_MB, DEFAULT_QUEUE_MAX_MB, 1)),
                mib(parse(settings, MIN_FREE_MB, DEFAULT_MIN_FREE_MB, 0)),
                mib(parse(settings, MAX_RECORD_MB, DEFAULT_MAX_RECORD_MB, 1)),
                Optional.ofNullable(settings.get(DIR)));
    }

    /** The archive directory: {@code dir}, or {@code <ledgerPath>-history} beside the ledger. */
    Path directory(String ledgerPath) {
        return dir.map(Path::of).orElseGet(() -> Path.of(ledgerPath + "-history"));
    }

    private static long parse(Map<String, String> settings, String key, long defaultValue, long minimum) {
        String configured = settings.get(key);
        if (configured == null || configured.isBlank()) {
            return defaultValue;
        }
        long value;
        try {
            value = Long.parseLong(configured.trim());
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(key + " must be an integer of at least " + minimum, failure);
        }
        if (value < minimum || value > Long.MAX_VALUE / (1024 * 1024)) {
            throw new IllegalArgumentException(key + " must be an integer of at least " + minimum);
        }
        return value;
    }

    private static long mib(long megabytes) {
        return megabytes * 1024 * 1024;
    }
}
