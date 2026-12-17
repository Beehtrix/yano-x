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
 * @param segmentHeights    a queued range is sealed once it holds this many heights
 * @param segmentMaxBytes   it is also sealed at this many bytes of write records; a segment holds at most this many
 *                          (more only when its one height alone exceeds it)
 * @param segmentMaxSeconds it is also sealed once its oldest height has been queued this long
 * @param memoryLimitBytes  DuckDB's {@code memory_limit} for each seal
 */
record StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir,
                            long segmentHeights, long segmentMaxBytes, long segmentMaxSeconds,
                            long memoryLimitBytes) {
    static final String QUEUE_MAX_MB = "storage.history.queue-max-mb";
    static final String MIN_FREE_MB = "storage.history.min-free-mb";
    static final String MAX_RECORD_MB = "storage.history.max-record-mb";
    static final String DIR = "storage.history.dir";
    static final String SEGMENT_HEIGHTS = "storage.history.segment-heights";
    static final String SEGMENT_MAX_MB = "storage.history.segment-max-mb";
    static final String SEGMENT_MAX_SECONDS = "storage.history.segment-max-seconds";
    static final String MEMORY_LIMIT_MB = "storage.history.memory-limit-mb";
    static final long DEFAULT_QUEUE_MAX_MB = 16_384;
    static final long DEFAULT_MIN_FREE_MB = 4_096;
    static final long DEFAULT_MAX_RECORD_MB = 64;
    static final long DEFAULT_SEGMENT_HEIGHTS = 10_000;
    static final long DEFAULT_SEGMENT_MAX_MB = 512;
    static final long DEFAULT_SEGMENT_MAX_SECONDS = 900;
    static final long DEFAULT_MEMORY_LIMIT_MB = 256;
    /**
     * The smallest DuckDB memory limit accepted for a seal; it must also be at least {@link #RECORDS_PER_MEMORY_LIMIT}
     * times {@code max-record-mb}.
     */
    static final long MIN_MEMORY_LIMIT_MB = 64;
    /** {@code memory-limit-mb} holds at least this many of the largest records (ADR-076 D4). */
    static final long RECORDS_PER_MEMORY_LIMIT = 4;
    static final StateHistorySettings DEFAULTS = new StateHistorySettings(
            mib(DEFAULT_QUEUE_MAX_MB), mib(DEFAULT_MIN_FREE_MB), mib(DEFAULT_MAX_RECORD_MB), Optional.empty());

    StateHistorySettings {
        if (queueMaxBytes <= 0 || minFreeBytes < 0 || maxRecordBytes <= 0 || segmentHeights <= 0
                || segmentMaxBytes <= 0 || segmentMaxSeconds <= 0 || memoryLimitBytes <= 0) {
            throw new IllegalArgumentException("state history bounds must be positive");
        }
        if (queueMaxBytes < maxRecordBytes) {
            throw new IllegalArgumentException(QUEUE_MAX_MB + " must be at least " + MAX_RECORD_MB);
        }
        if (memoryLimitBytes / RECORDS_PER_MEMORY_LIMIT < maxRecordBytes) {
            throw new IllegalArgumentException(MEMORY_LIMIT_MB + " must be at least " + RECORDS_PER_MEMORY_LIMIT
                    + " times " + MAX_RECORD_MB);
        }
        dir = dir.map(String::trim).filter(value -> !value.isEmpty());
    }

    /** The queue bounds and directory with the default sealing settings. */
    StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir) {
        this(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, DEFAULT_SEGMENT_HEIGHTS, mib(DEFAULT_SEGMENT_MAX_MB),
                DEFAULT_SEGMENT_MAX_SECONDS, mib(DEFAULT_MEMORY_LIMIT_MB));
    }

    static StateHistorySettings from(Map<String, String> settings) {
        return new StateHistorySettings(
                mib(parse(settings, QUEUE_MAX_MB, DEFAULT_QUEUE_MAX_MB, 1)),
                mib(parse(settings, MIN_FREE_MB, DEFAULT_MIN_FREE_MB, 0)),
                mib(parse(settings, MAX_RECORD_MB, DEFAULT_MAX_RECORD_MB, 1)),
                Optional.ofNullable(settings.get(DIR)),
                parse(settings, SEGMENT_HEIGHTS, DEFAULT_SEGMENT_HEIGHTS, 1),
                mib(parse(settings, SEGMENT_MAX_MB, DEFAULT_SEGMENT_MAX_MB, 1)),
                parse(settings, SEGMENT_MAX_SECONDS, DEFAULT_SEGMENT_MAX_SECONDS, 1),
                mib(parse(settings, MEMORY_LIMIT_MB, DEFAULT_MEMORY_LIMIT_MB, MIN_MEMORY_LIMIT_MB)));
    }

    /** These settings with other sealing thresholds (tests). */
    StateHistorySettings withSealing(long heights, long maxBytes, long maxSeconds) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, heights, maxBytes, maxSeconds,
                memoryLimitBytes);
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
