package org.yanoproject.x.framework.runtime.appchain;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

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
 * @param snapshotEveryHeights a snapshot is folded at every multiple of this many heights (ADR-076 D5)
 * @param snapshotKeep         the newest snapshots kept locally; older folded ones are deleted unless the deletion
 *                             rule keeps them (D5, D7)
 * @param publicUrl            where an {@code appchain history serve} for this chain answers, advertised with
 *                             {@code STATE_PRUNED} (D8, Q8); empty when none
 * @param upload               the stores the archive is uploaded to and when local copies may go (D7)
 * @param archiveBodies        the optional body archive (D11): each segment also holds its heights' messages, and
 *                             the retention tick strips bodies the archive holds in a checked copy
 */
record StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir,
                            long segmentHeights, long segmentMaxBytes, long segmentMaxSeconds,
                            long snapshotEveryHeights, int snapshotKeep,
                            Optional<String> publicUrl, Upload upload, boolean archiveBodies) {
    static final String QUEUE_MAX_MB = "storage.history.queue-max-mb";
    static final String MIN_FREE_MB = "storage.history.min-free-mb";
    static final String MAX_RECORD_MB = "storage.history.max-record-mb";
    static final String DIR = "storage.history.dir";
    static final String SEGMENT_HEIGHTS = "storage.history.segment-heights";
    static final String SEGMENT_MAX_MB = "storage.history.segment-max-mb";
    static final String SEGMENT_MAX_SECONDS = "storage.history.segment-max-seconds";
    static final String SNAPSHOT_EVERY_HEIGHTS = "storage.history.snapshot-every-heights";
    static final String SNAPSHOT_KEEP = "storage.history.snapshot-keep";
    static final String PUBLIC_URL = "storage.history.public-url";
    static final String STORES = "storage.history.stores";
    static final String LOCAL_RETENTION = "storage.history.local-retention";
    static final String UPLOAD_MAX_MBPS = "storage.history.upload-max-mbps";
    static final String ARCHIVE_BODIES = "storage.history.archive-bodies";
    static final long DEFAULT_QUEUE_MAX_MB = 16_384;
    static final long DEFAULT_MIN_FREE_MB = 4_096;
    static final long DEFAULT_MAX_RECORD_MB = 64;
    /** The largest {@code max-record-mb}: a record is one chunk in memory, read and written whole (ADR-076 H6). */
    static final long MAX_MAX_RECORD_MB = 1_024;
    static final long DEFAULT_SEGMENT_HEIGHTS = 10_000;
    /**
     * At most this many heights per segment: a manifest holds a digest per height, and this keeps it well under the
     * 64 MiB a store reader accepts for a manifest (ADR-076 D7).
     */
    static final long MAX_SEGMENT_HEIGHTS = 100_000;
    static final long DEFAULT_SEGMENT_MAX_MB = 512;
    static final long DEFAULT_SEGMENT_MAX_SECONDS = 900;
    static final long DEFAULT_SNAPSHOT_EVERY_HEIGHTS = 100_000;
    static final int DEFAULT_SNAPSHOT_KEEP = 2;
    static final StateHistorySettings DEFAULTS = new StateHistorySettings(
            mib(DEFAULT_QUEUE_MAX_MB), mib(DEFAULT_MIN_FREE_MB), mib(DEFAULT_MAX_RECORD_MB), Optional.empty());
    /** A store alias: it names a marker directory, so it is a plain name. */
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    /**
     * When a local copy that is the archive's only copy (a segment, a snapshot not folded here) may be deleted once
     * every configured store holds it (ADR-076 D7): never ({@code all}), once its newest height is at least
     * {@code heights} below the tip, or once the block at its newest height is older than {@code age}.
     */
    record LocalRetention(Kind kind, long heights, Duration age) {
        enum Kind { ALL, HEIGHTS, AGE }

        static final LocalRetention ALL = new LocalRetention(Kind.ALL, 0, Duration.ZERO);

        LocalRetention {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(age, "age");
            if (kind == Kind.HEIGHTS && heights < 1 || kind == Kind.AGE && (age.isNegative() || age.isZero())) {
                throw new IllegalArgumentException(LOCAL_RETENTION + " must be all, a positive height count or a "
                        + "positive duration");
            }
        }

        /**
         * Whether an object whose newest height is {@code height} is old enough to leave the local disk.
         *
         * @param blockTimeMs the block time of {@code height}, or -1 when unknown (then it is not old enough)
         */
        boolean allows(long height, long tip, long blockTimeMs, long nowMs) {
            return switch (kind) {
                case ALL -> false;
                case HEIGHTS -> tip - height >= heights;
                case AGE -> blockTimeMs >= 0 && nowMs - blockTimeMs >= age.toMillis();
            };
        }

        /** As configured: {@code all}, a height count or a duration. */
        String describe() {
            return switch (kind) {
                case ALL -> "all";
                case HEIGHTS -> Long.toString(heights);
                case AGE -> age.toString();
            };
        }

        static LocalRetention parse(String value) {
            if (value == null || value.isBlank()) {
                return ALL;
            }
            String trimmed = value.trim().toLowerCase(Locale.ROOT);
            if (trimmed.equals("all")) {
                return ALL;
            }
            try {
                if (trimmed.matches("\\d+")) {
                    return new LocalRetention(Kind.HEIGHTS, Long.parseLong(trimmed), Duration.ZERO);
                }
                if (trimmed.matches("\\d+[smhd]")) {
                    long amount = Long.parseLong(trimmed.substring(0, trimmed.length() - 1));
                    Duration age = switch (trimmed.charAt(trimmed.length() - 1)) {
                        case 's' -> Duration.ofSeconds(amount);
                        case 'm' -> Duration.ofMinutes(amount);
                        case 'h' -> Duration.ofHours(amount);
                        default -> Duration.ofDays(amount);
                    };
                    return new LocalRetention(Kind.AGE, 0, age);
                }
                if (trimmed.startsWith("p")) {
                    return new LocalRetention(Kind.AGE, 0, Duration.parse(trimmed.toUpperCase(Locale.ROOT)));
                }
            } catch (ArithmeticException | NumberFormatException | java.time.format.DateTimeParseException invalid) {
                // Refused below with the setting's name.
            }
            throw new IllegalArgumentException(LOCAL_RETENTION + " must be all, a height count such as 100000, or "
                    + "a duration such as 30d, 12h or P30D; got '" + value + "'");
        }
    }

    /**
     * Upload to object stores (ADR-076 D7).
     *
     * @param stores            aliases of {@code state-publication-stores.<type>.targets.<alias>} targets, in
     *                          configuration order; empty for none
     * @param localRetention    when a local sole copy may go once every store holds it
     * @param maxBytesPerSecond the uploader's average rate; 0 for no limit
     */
    record Upload(List<String> stores, LocalRetention localRetention, long maxBytesPerSecond) {
        static final Upload NONE = new Upload(List.of(), LocalRetention.ALL, 0);

        Upload {
            stores = List.copyOf(stores);
            Objects.requireNonNull(localRetention, "localRetention");
            if (maxBytesPerSecond < 0) {
                throw new IllegalArgumentException(UPLOAD_MAX_MBPS + " must be positive");
            }
            for (String alias : stores) {
                if (!ALIAS.matcher(alias).matches()) {
                    throw new IllegalArgumentException(STORES + " names '" + alias + "': a store alias is letters, "
                            + "digits, '-' and '_' (at most 64)");
                }
            }
            if (new LinkedHashSet<>(stores).size() != stores.size()) {
                throw new IllegalArgumentException(STORES + " names a store twice");
            }
        }

        static Upload from(Map<String, String> settings) {
            List<String> stores = new ArrayList<>();
            String listed = settings.get(STORES);
            if (listed != null) {
                for (String alias : listed.split(",")) {
                    if (!alias.isBlank()) {
                        stores.add(alias.trim());
                    }
                }
            }
            long mbps = parse(settings, UPLOAD_MAX_MBPS, 0, 1);
            // Megabits per second: 125,000 bytes each.
            return new Upload(stores, LocalRetention.parse(settings.get(LOCAL_RETENTION)), mbps * 125_000);
        }
    }

    StateHistorySettings {
        if (queueMaxBytes <= 0 || minFreeBytes < 0 || maxRecordBytes <= 0 || segmentHeights <= 0
                || segmentMaxBytes <= 0 || segmentMaxSeconds <= 0
                || snapshotEveryHeights <= 0 || snapshotKeep <= 0) {
            throw new IllegalArgumentException("state history bounds must be positive");
        }
        if (maxRecordBytes > mib(MAX_MAX_RECORD_MB)) {
            throw new IllegalArgumentException(MAX_RECORD_MB + " must be at most " + MAX_MAX_RECORD_MB);
        }
        if (queueMaxBytes < maxRecordBytes) {
            throw new IllegalArgumentException(QUEUE_MAX_MB + " must be at least " + MAX_RECORD_MB);
        }
        if (segmentHeights > MAX_SEGMENT_HEIGHTS) {
            throw new IllegalArgumentException(SEGMENT_HEIGHTS + " must be at most " + MAX_SEGMENT_HEIGHTS
                    + ", so a segment's manifest stays readable from a store");
        }
        dir = dir.map(String::trim).filter(value -> !value.isEmpty());
        publicUrl = publicUrl.map(String::trim).filter(value -> !value.isEmpty());
        publicUrl.ifPresent(StateHistorySettings::requireHttpUrl);
        Objects.requireNonNull(upload, "upload");
    }

    /** The queue bounds, directory and sealing settings with the default snapshot settings and no public URL. */
    StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir,
                         long segmentHeights, long segmentMaxBytes, long segmentMaxSeconds) {
        this(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, segmentHeights, segmentMaxBytes, segmentMaxSeconds,
                DEFAULT_SNAPSHOT_EVERY_HEIGHTS, DEFAULT_SNAPSHOT_KEEP, Optional.empty(), Upload.NONE, false);
    }

    /** The queue bounds and directory with the default sealing settings. */
    StateHistorySettings(long queueMaxBytes, long minFreeBytes, long maxRecordBytes, Optional<String> dir) {
        this(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, DEFAULT_SEGMENT_HEIGHTS, mib(DEFAULT_SEGMENT_MAX_MB),
                DEFAULT_SEGMENT_MAX_SECONDS);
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
                parse(settings, SNAPSHOT_EVERY_HEIGHTS, DEFAULT_SNAPSHOT_EVERY_HEIGHTS, 1),
                Math.toIntExact(Math.min(Integer.MAX_VALUE, parse(settings, SNAPSHOT_KEEP, DEFAULT_SNAPSHOT_KEEP, 1))),
                Optional.ofNullable(settings.get(PUBLIC_URL)),
                Upload.from(settings),
                parseBoolean(settings, ARCHIVE_BODIES));
    }

    /** These settings with other sealing thresholds (tests). */
    StateHistorySettings withSealing(long heights, long maxBytes, long maxSeconds) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, heights, maxBytes, maxSeconds,
                snapshotEveryHeights, snapshotKeep, publicUrl, upload, archiveBodies);
    }

    /** These settings with other snapshot settings (tests). */
    StateHistorySettings withSnapshots(long everyHeights, int keep) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, segmentHeights,
                segmentMaxBytes, segmentMaxSeconds, everyHeights, keep, publicUrl, upload, archiveBodies);
    }

    /** These settings with other upload settings (tests). */
    StateHistorySettings withUpload(Upload other) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, segmentHeights,
                segmentMaxBytes, segmentMaxSeconds, snapshotEveryHeights, snapshotKeep, publicUrl, other, archiveBodies);
    }

    /** These settings with the body archive (D11) on or off (tests). */
    StateHistorySettings withArchiveBodies(boolean on) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, segmentHeights,
                segmentMaxBytes, segmentMaxSeconds, snapshotEveryHeights, snapshotKeep, publicUrl, upload, on);
    }

    /** These settings with a public URL (tests). */
    StateHistorySettings withPublicUrl(String url) {
        return new StateHistorySettings(queueMaxBytes, minFreeBytes, maxRecordBytes, dir, segmentHeights,
                segmentMaxBytes, segmentMaxSeconds, snapshotEveryHeights, snapshotKeep, Optional.ofNullable(url),
                upload, archiveBodies);
    }

    private static void requireHttpUrl(String url) {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(PUBLIC_URL + " must be an http or https URL", invalid);
        }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null) {
            throw new IllegalArgumentException(PUBLIC_URL + " must be an http or https URL");
        }
    }

    /** The archive directory: {@code dir}, or {@code <ledgerPath>-history} beside the ledger. */
    Path directory(String ledgerPath) {
        return dir.map(Path::of).orElseGet(() -> Path.of(ledgerPath + "-history"));
    }

    private static boolean parseBoolean(Map<String, String> settings, String key) {
        String configured = settings.get(key);
        if (configured == null || configured.isBlank()) {
            return false;
        }
        String value = configured.trim().toLowerCase(Locale.ROOT);
        if (!value.equals("true") && !value.equals("false")) {
            throw new IllegalArgumentException(key + " must be true or false");
        }
        return value.equals("true");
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
