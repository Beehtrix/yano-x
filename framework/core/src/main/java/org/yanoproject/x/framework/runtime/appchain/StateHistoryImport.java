package org.yanoproject.x.framework.runtime.appchain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * {@code appchain history import} (ADR-076 D9): copies the segments and snapshots of another archive (a replay archive
 * node's directory or store) that overlap a node's gaps into the node's archive directory, after checking every height
 * they hold against the trusted roots. Imported objects keep their own names and ranges (D4); nothing of the node's
 * ledger is written: the node's coverage (D6) counts them because they are present.
 *
 * <p>Each selected object is first copied into a staging directory inside the archive ({@code .import-…}, which no
 * reader lists), every file checked against its manifest by compressed size and SHA-256. The check reads those staged
 * copies together with the archive ({@link StateHistoryRebuilder#check}), so what was checked is byte for byte what is
 * installed. Only when every selected object passes is each renamed to its final name and the directory fsynced; any
 * failure installs nothing. Overlapping segments are allowed (D4). One import runs at a time on an archive: a staging
 * directory left by an interrupted one is deleted when the next starts.</p>
 */
public final class StateHistoryImport {
    static final String STAGING_PREFIX = ".import-";

    /**
     * One import.
     *
     * @param archive        the node's archive directory, written
     * @param from           the archive imported from (untrusted)
     * @param gaps           the heights to fill, inclusive ranges: the node's gaps and the heights below its archive
     *                       start
     * @param work           where the check's scratch directory is made
     * @param bases          materialized snapshots the check keeps at once
     * @param maxRecordBytes the node's {@code storage.history.max-record-mb}, in bytes
     */
    public record Request(Path archive, StateHistorySource from, String chainId, String genesisIdHex,
                          String stateProfile, StateHistoryRebuilder.Trust trust, List<long[]> gaps, Path work,
                          int bases, long maxRecordBytes) {
        public Request {
            Objects.requireNonNull(archive, "archive");
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(trust, "trust");
            gaps = List.copyOf(gaps);
        }
    }

    /**
     * What an import did.
     *
     * @param segments       the segments imported
     * @param snapshots      the snapshots imported
     * @param alreadyPresent objects of the source the archive already holds under the same name (same content)
     * @param aboveTip       segments of the source that reach above the trusted tip; not imported
     * @param heightsChecked heights replayed and checked
     * @param uncovered      the heights of {@code gaps} that no segment of the archive holds after the import
     * @param problems       objects of the source that were ignored (unreadable, incomplete, another chain)
     */
    public record Report(List<String> segments, List<String> snapshots, List<String> alreadyPresent,
                         List<String> aboveTip, long heightsChecked, List<long[]> uncovered, List<String> problems) {
    }

    private StateHistoryImport() {
    }

    /** Runs one import; a refusal names the first height that did not match, and nothing is installed then. */
    public static Report run(Request request, Consumer<String> progress) throws StateHistoryRefusal, IOException {
        StateHistorySegment.ChainIdentity chain = new StateHistorySegment.ChainIdentity(request.chainId(),
                request.genesisIdHex(), request.stateProfile());
        StateHistoryArchiveView source = StateHistoryArchiveView.scan(request.from(), chain);
        LocalStateHistorySource archive = new LocalStateHistorySource(request.archive());
        List<String> haveSegments = archive.names(StateHistorySource.Kind.SEGMENT);
        List<String> haveSnapshots = archive.names(StateHistorySource.Kind.SNAPSHOT);
        long tip = request.trust().tipHeight();

        List<StateHistoryArchiveView.Segment> segments = new ArrayList<>();
        List<StateHistoryArchiveView.Snapshot> snapshots = new ArrayList<>();
        List<String> alreadyPresent = new ArrayList<>();
        List<String> aboveTip = new ArrayList<>();
        for (StateHistoryArchiveView.Segment segment : source.segments()) {
            if (!overlaps(request.gaps(), segment.from(), segment.to())) {
                continue;
            }
            if (haveSegments.contains(segment.name())) {
                alreadyPresent.add(segment.name());
            } else if (segment.to() > tip) {
                aboveTip.add(segment.name());
            } else {
                segments.add(segment);
            }
        }
        for (StateHistoryArchiveView.Snapshot snapshot : source.snapshots()) {
            if (snapshot.bad() || snapshot.height() > tip
                    || !overlaps(request.gaps(), snapshot.height(), snapshot.height())) {
                continue;
            }
            if (haveSnapshots.contains(snapshot.name())) {
                alreadyPresent.add(snapshot.name());
            } else {
                snapshots.add(snapshot);
            }
        }
        if (segments.isEmpty() && snapshots.isEmpty()) {
            return new Report(List.of(), List.of(), alreadyPresent, aboveTip, 0,
                    uncovered(request.archive(), chain, request.gaps()), source.problems());
        }

        // A staging directory an interrupted import left behind holds nothing installed; one import runs at a time.
        try (java.util.stream.Stream<Path> entries = Files.list(request.archive())) {
            for (Path stale : entries.filter(path -> path.getFileName().toString().startsWith(STAGING_PREFIX))
                    .toList()) {
                StateHistorySegment.deleteTree(stale);
            }
        }
        Path staging = request.archive().resolve(STAGING_PREFIX + ProcessHandle.current().pid() + "-"
                + System.nanoTime());
        try {
            Map<Path, Path> installs = new LinkedHashMap<>();
            for (StateHistoryArchiveView.Snapshot snapshot : snapshots) {
                progress.accept("copying snapshot " + snapshot.name());
                installs.put(stage(request.from(), staging, StateHistorySource.Kind.SNAPSHOT, snapshot.name()),
                        request.archive().resolve(StateHistorySnapshot.SNAPSHOTS).resolve(snapshot.name()));
            }
            for (StateHistoryArchiveView.Segment segment : segments) {
                progress.accept("copying segment " + segment.name());
                installs.put(stage(request.from(), staging, StateHistorySource.Kind.SEGMENT, segment.name()),
                        request.archive().resolve(StateHistorySegment.SEGMENTS).resolve(segment.name()));
            }
            long checked;
            try (StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(
                    StateHistorySource.layered(request.archive(), StateHistorySource.local(staging)),
                    request.chainId(), request.genesisIdHex(), request.stateProfile(), request.trust(),
                    request.work(), request.bases(), request.maxRecordBytes())) {
                checked = rebuilder.check(segments.stream().map(StateHistoryArchiveView.Segment::name).toList(),
                        snapshots.stream().map(StateHistoryArchiveView.Snapshot::name).toList(), progress);
            }
            List<String> importedSegments = new ArrayList<>();
            List<String> importedSnapshots = new ArrayList<>();
            for (Map.Entry<Path, Path> install : installs.entrySet()) {
                Path target = install.getValue();
                String name = target.getFileName().toString();
                if (Files.exists(target)) {
                    // Sealed or imported meanwhile under the same name, so with the same manifest.
                    alreadyPresent.add(name);
                    continue;
                }
                Path parent = target.getParent();
                if (!Files.isDirectory(parent)) {
                    Files.createDirectories(parent);
                    StateHistorySegment.fsync(parent.getParent());
                }
                Files.move(install.getKey(), target, StandardCopyOption.ATOMIC_MOVE);
                StateHistorySegment.fsync(parent);
                (parent.getFileName().toString().equals(StateHistorySegment.SEGMENTS) ? importedSegments
                        : importedSnapshots).add(name);
            }
            return new Report(importedSegments, importedSnapshots, alreadyPresent, aboveTip, checked,
                    uncovered(request.archive(), chain, request.gaps()), source.problems());
        } finally {
            StateHistorySegment.deleteTree(staging);
        }
    }

    /**
     * Copies one object into {@code staging/<kind>/<name>/}, checking every file against the manifest the name binds
     * (by compressed size and SHA-256) and fsyncing each file and the directory. Returns the staged directory.
     */
    private static Path stage(StateHistorySource from, Path staging, StateHistorySource.Kind kind, String name)
            throws StateHistoryRefusal, IOException {
        byte[] manifestBytes = from.manifest(kind, name);
        Map<String, String[]> files = new LinkedHashMap<>();
        long height;
        try {
            if (kind == StateHistorySource.Kind.SEGMENT) {
                StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(name, manifestBytes);
                height = manifest.from();
                manifest.files().forEach(file -> files.put(file.name(),
                        new String[]{Long.toString(file.bytes()), file.sha256()}));
            } else {
                StateHistorySnapshot.Manifest manifest = StateHistorySnapshot.readManifest(name, manifestBytes);
                height = manifest.height();
                manifest.parts().forEach(part -> files.put(part.name(),
                        new String[]{Long.toString(part.bytes()), part.sha256()}));
            }
        } catch (IllegalArgumentException unreadable) {
            throw new IOException(kind.directory() + "/" + name + " has an unreadable manifest: "
                    + unreadable.getMessage(), unreadable);
        }
        Path directory = staging.resolve(kind.directory()).resolve(name);
        Files.createDirectories(directory);
        for (Map.Entry<String, String[]> file : files.entrySet()) {
            Path target = directory.resolve(file.getKey());
            Files.copy(from.file(kind, name, file.getKey()), target, StandardCopyOption.REPLACE_EXISTING);
            long size = Files.size(target);
            if (size != Long.parseLong(file.getValue()[0])) {
                throw new StateHistoryRefusal(height, kind.directory() + "/" + name + "/" + file.getKey() + " has "
                        + size + " bytes, not the " + file.getValue()[0] + " its manifest lists");
            }
            if (!StateHistorySegment.sha256Hex(target).equals(file.getValue()[1])) {
                throw new StateHistoryRefusal(height, kind.directory() + "/" + name + "/" + file.getKey()
                        + " does not match its manifest's SHA-256");
            }
            StateHistorySegment.fsync(target);
        }
        Path manifest = directory.resolve(StateHistorySegment.MANIFEST);
        Files.write(manifest, manifestBytes);
        StateHistorySegment.fsync(manifest);
        StateHistorySegment.fsync(directory);
        return directory;
    }

    private static boolean overlaps(List<long[]> ranges, long from, long to) {
        for (long[] range : ranges) {
            if (from <= range[1] && to >= range[0]) {
                return true;
            }
        }
        return false;
    }

    /** The heights of {@code gaps} that no present segment of the archive holds, as inclusive ranges. */
    static List<long[]> uncovered(Path archive, StateHistorySegment.ChainIdentity chain, List<long[]> gaps)
            throws IOException {
        List<long[]> held = new ArrayList<>();
        StateHistoryArchiveView.scan(StateHistorySource.local(archive), chain).segments()
                .forEach(segment -> held.add(new long[]{segment.from(), segment.to()}));
        held.sort((a, b) -> Long.compare(a[0], b[0]));
        List<long[]> uncovered = new ArrayList<>();
        for (long[] gap : gaps) {
            long next = gap[0];
            for (long[] range : held) {
                if (next > gap[1]) {
                    break;
                }
                if (range[1] < next) {
                    continue;
                }
                if (range[0] > gap[1]) {
                    break;
                }
                if (range[0] > next) {
                    uncovered.add(new long[]{next, range[0] - 1});
                }
                next = Math.max(next, range[1] + 1);
            }
            if (next <= gap[1]) {
                uncovered.add(new long[]{next, gap[1]});
            }
        }
        return uncovered;
    }
}
