package org.yanoproject.x.framework.runtime.appchain;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
 * failure installs nothing. Overlapping segments are allowed (D4). One import runs at a time on an archive (it holds
 * {@code .import.lock}): a staging directory left by an interrupted one is deleted when the next starts. A crash
 * during the renames leaves a smaller import of checked objects, which a rerun completes.</p>
 *
 * <p>Entry parts (D5, D9, r16a). An imported snapshot brings every shared entry part it references that the archive
 * lacks or holds damaged (a part there under its name with the manifest's size and SHA-256 counts as present): they are
 * staged and checked with it, installed before its directory, and {@code entries/} is fsynced after their renames and
 * before the directory's rename. With or without a gap, every entry part a local snapshot manifest references that is
 * missing or fails its checksum is restored in place first: fetched from the source by name, checked against the local
 * manifest's size and SHA-256, fsynced and renamed over the damaged file, then {@code entries/} is fsynced.</p>
 */
public final class StateHistoryImport {
    static final String STAGING_PREFIX = ".import-";
    /** Held while an import runs, so two never stage or install into one archive at once. */
    static final String LOCK_FILE = ".import.lock";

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
     * @param archiveBodies  the node sets {@code storage.history.archive-bodies} (D11): a segment without a body part
     *                       is not imported, since the node's body archive cannot pass its heights
     */
    public record Request(Path archive, StateHistorySource from, String chainId, String genesisIdHex,
                          String stateProfile, StateHistoryRebuilder.Trust trust, List<long[]> gaps, Path work,
                          int bases, long maxRecordBytes, boolean archiveBodies) {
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
     * @param withoutBodies  segments of the source without a body part, on a node that archives bodies; not imported
     * @param heightsChecked heights replayed and checked
     * @param uncovered      the heights of {@code gaps} that no segment of the archive holds after the import
     * @param problems       objects of the source that were ignored (unreadable, incomplete, another chain)
     * @param entryPartsRestored   entry parts local manifests reference that were missing or damaged and are restored
     * @param entryPartsUnrestored entry parts local manifests reference that are missing or damaged and the source
     *                             could not restore, each with why
     * @param entryPartsImported   entry parts installed with the imported snapshots
     */
    public record Report(List<String> segments, List<String> snapshots, List<String> alreadyPresent,
                         List<String> aboveTip, List<String> withoutBodies, long heightsChecked,
                         List<long[]> uncovered, List<String> problems,
                         List<String> entryPartsRestored, List<String> entryPartsUnrestored,
                         List<String> entryPartsImported) {

        /**
         * Why heights are still uncovered: a segment of the source holds them but has no body part, or reaches above
         * the trusted tip, or no segment of the source holds them yet.
         */
        public enum Uncovered { NO_BODY_PART, ABOVE_TIP, NOT_SEALED }

        /** The causes that apply to some {@link #uncovered} height; empty when nothing is uncovered. */
        public java.util.Set<Uncovered> whyUncovered() {
            List<String> heldElsewhere = new ArrayList<>(withoutBodies);
            heldElsewhere.addAll(aboveTip);
            java.util.Set<Uncovered> causes = java.util.EnumSet.noneOf(Uncovered.class);
            for (long[] gap : uncovered) {
                if (heightsIn(gap, withoutBodies) > 0) {
                    causes.add(Uncovered.NO_BODY_PART);
                }
                if (heightsIn(gap, aboveTip) > 0) {
                    causes.add(Uncovered.ABOVE_TIP);
                }
                if (heightsIn(gap, heldElsewhere) < gap[1] - gap[0] + 1) {
                    causes.add(Uncovered.NOT_SEALED);
                }
            }
            return causes;
        }

        /** How many heights of {@code gap} the named segments hold together. */
        private static long heightsIn(long[] gap, List<String> segments) {
            List<long[]> merged = new ArrayList<>();
            segments.stream().map(name -> StateHistorySegment.parseName(name).orElseThrow())
                    .sorted(java.util.Comparator.comparingLong(range -> range[0])).forEach(range -> {
                        long[] last = merged.isEmpty() ? null : merged.getLast();
                        if (last != null && range[0] <= last[1] + 1) {
                            last[1] = Math.max(last[1], range[1]);
                        } else {
                            merged.add(new long[]{range[0], range[1]});
                        }
                    });
            long held = 0;
            for (long[] range : merged) {
                held += Math.max(0, Math.min(gap[1], range[1]) - Math.max(gap[0], range[0]) + 1);
            }
            return held;
        }
    }

    private StateHistoryImport() {
    }

    /**
     * An import that cannot proceed for a reason about the archive rather than a height: another import holds the
     * lock, the archive holds another chain's objects, or an object of the same name is there but incomplete.
     * Nothing was installed.
     */
    public static final class Refused extends IOException {
        Refused(String message) {
            super(message);
        }
    }

    /** Runs one import; a refusal names the first height that did not match, and nothing is installed then. */
    public static Report run(Request request, Consumer<String> progress) throws StateHistoryRefusal, IOException {
        return run(request, progress, StateHistorySealer.Fsync.DEFAULT);
    }

    /** {@link #run(Request, Consumer)} with the fsync of the install's directories given (tests record the order). */
    static Report run(Request request, Consumer<String> progress, StateHistorySealer.Fsync fsync)
            throws StateHistoryRefusal, IOException {
        Path lockFile = request.archive().resolve(LOCK_FILE);
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = tryLock(channel);
            if (lock == null) {
                throw new Refused("another import is running on " + request.archive() + " (it holds " + LOCK_FILE
                        + "); run this one after it ends");
            }
            try (lock) {
                return locked(request, progress, fsync);
            }
        }
    }

    /** The archive's import lock, or null when another import (in this process or another) holds it. */
    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException heldHere) {
            return null;
        }
    }

    private static Report locked(Request request, Consumer<String> progress, StateHistorySealer.Fsync fsync)
            throws StateHistoryRefusal, IOException {
        StateHistorySegment.ChainIdentity chain = new StateHistorySegment.ChainIdentity(request.chainId(),
                request.genesisIdHex(), request.stateProfile());
        List<String> restored = new ArrayList<>();
        List<String> unrestored = new ArrayList<>();
        restoreEntryParts(request, chain, progress, restored, unrestored);
        LocalState local = LocalState.scan(request.archive(), chain);
        StateHistoryArchiveView source = StateHistoryArchiveView.scan(request.from(), chain);
        long tip = request.trust().tipHeight();

        List<StateHistoryArchiveView.Segment> segments = new ArrayList<>();
        List<StateHistoryArchiveView.Snapshot> snapshots = new ArrayList<>();
        List<String> alreadyPresent = new ArrayList<>();
        List<String> aboveTip = new ArrayList<>();
        List<String> withoutBodies = new ArrayList<>();
        for (StateHistoryArchiveView.Segment segment : source.segments()) {
            if (!overlaps(request.gaps(), segment.from(), segment.to())) {
                continue;
            }
            if (local.present(StateHistorySource.Kind.SEGMENT, segment.name())) {
                alreadyPresent.add(segment.name());
                continue;
            }
            boolean above = segment.to() > tip;
            // Its heights would hold the node's body archive back for good: they could never be archived.
            boolean noBodies = request.archiveBodies() && !segment.hasBodies();
            if (above) {
                aboveTip.add(segment.name());
            }
            if (noBodies) {
                withoutBodies.add(segment.name());
            }
            if (!above && !noBodies) {
                local.requireAbsent(StateHistorySource.Kind.SEGMENT, segment.name());
                segments.add(segment);
            }
        }
        for (StateHistoryArchiveView.Snapshot snapshot : source.snapshots()) {
            if (snapshot.bad() || snapshot.height() > tip
                    || !overlaps(request.gaps(), snapshot.height(), snapshot.height())) {
                continue;
            }
            if (local.present(StateHistorySource.Kind.SNAPSHOT, snapshot.name())) {
                alreadyPresent.add(snapshot.name());
            } else {
                local.requireAbsent(StateHistorySource.Kind.SNAPSHOT, snapshot.name());
                snapshots.add(snapshot);
            }
        }
        if (segments.isEmpty() && snapshots.isEmpty()) {
            return new Report(List.of(), List.of(), alreadyPresent, aboveTip, withoutBodies, 0,
                    uncovered(request.archive(), chain, request.gaps()), source.problems(), restored, unrestored,
                    List.of());
        }

        // A staging directory an interrupted import left behind holds nothing installed; this import holds the lock.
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
            Map<String, Path> stagedEntryParts = new LinkedHashMap<>();
            for (StateHistoryArchiveView.Snapshot snapshot : snapshots) {
                progress.accept("copying snapshot " + snapshot.name());
                installs.put(stage(request.from(), staging, StateHistorySource.Kind.SNAPSHOT, snapshot.name()),
                        request.archive().resolve(StateHistorySnapshot.SNAPSHOTS).resolve(snapshot.name()));
                stageEntryParts(request, staging, snapshot, stagedEntryParts);
            }
            for (StateHistoryArchiveView.Segment segment : segments) {
                progress.accept("copying segment " + segment.name());
                installs.put(stage(request.from(), staging, StateHistorySource.Kind.SEGMENT, segment.name()),
                        request.archive().resolve(StateHistorySegment.SEGMENTS).resolve(segment.name()));
            }
            long checked;
            // The staged copies, then the archive, then the source: heights below a staged segment that only the
            // source holds (its prefix, when the node keeps it in a store) still give the base, which is checked
            // against the trusted root; only the staged objects are installed.
            // The staged copies first: an entry part staged to replace a damaged local one must be the one read.
            try (StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(
                    StateHistorySource.layered(staging, StateHistorySource.layered(request.archive(),
                            request.from())),
                    request.chainId(), request.genesisIdHex(), request.stateProfile(), request.trust(),
                    request.work(), request.bases(), request.maxRecordBytes())) {
                checked = rebuilder.check(segments.stream().map(StateHistoryArchiveView.Segment::name).toList(),
                        snapshots.stream().map(StateHistoryArchiveView.Snapshot::name).toList(), progress);
            }
            List<String> importedSegments = new ArrayList<>();
            List<String> importedSnapshots = new ArrayList<>();
            // r16a: the entry parts get their names and entries/ is fsynced before any snapshot directory is renamed.
            // The fsync runs even when nothing is staged: a rerun after a crash between the parts' renames and the
            // fsync finds them present and stages none.
            if (!snapshots.isEmpty()) {
                Path entries = entriesDirectory(request.archive());
                for (Map.Entry<String, Path> part : stagedEntryParts.entrySet()) {
                    Files.move(part.getValue(), entries.resolve(part.getKey()), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                }
                fsync.fsync(entries);
            }
            for (Map.Entry<Path, Path> install : installs.entrySet()) {
                Path target = install.getValue();
                String name = target.getFileName().toString();
                Path parent = target.getParent();
                StateHistorySource.Kind kind = parent.getFileName().toString().equals(StateHistorySegment.SEGMENTS)
                        ? StateHistorySource.Kind.SEGMENT : StateHistorySource.Kind.SNAPSHOT;
                if (Files.exists(target)) {
                    // Sealed meanwhile under the same name: counted only when the archive reads it complete.
                    LocalState now = LocalState.scan(request.archive(), chain);
                    if (!now.present(kind, name)) {
                        now.requireAbsent(kind, name);
                    }
                    alreadyPresent.add(name);
                    continue;
                }
                if (!Files.isDirectory(parent)) {
                    Files.createDirectories(parent);
                    fsync.fsync(parent.getParent());
                }
                Files.move(install.getKey(), target, StandardCopyOption.ATOMIC_MOVE);
                fsync.fsync(parent);
                (kind == StateHistorySource.Kind.SEGMENT ? importedSegments : importedSnapshots).add(name);
            }
            return new Report(importedSegments, importedSnapshots, alreadyPresent, aboveTip, withoutBodies, checked,
                    uncovered(request.archive(), chain, request.gaps()), source.problems(), restored, unrestored,
                    List.copyOf(stagedEntryParts.keySet()));
        } finally {
            StateHistorySegment.deleteTree(staging);
        }
    }

    /** {@code entries/} of the archive, created (and its parent fsynced) when missing. */
    private static Path entriesDirectory(Path archive) throws IOException {
        Path entries = archive.resolve(StateHistorySnapshot.ENTRIES);
        if (!Files.isDirectory(entries)) {
            Files.createDirectories(entries);
            StateHistorySegment.fsync(archive);
        }
        return entries;
    }

    /** Whether the archive's {@code entries/<name>} is there with the size and SHA-256 of {@code part}. */
    private static boolean entryPartIntact(Path archive, StateHistorySnapshot.EntryPart part) throws IOException {
        Path path = archive.resolve(StateHistorySnapshot.ENTRIES).resolve(part.name());
        return Files.isRegularFile(path) && Files.size(path) == part.bytes()
                && StateHistorySegment.sha256Hex(path).equals(part.sha256());
    }

    /**
     * Copies {@code from}'s entry part {@code part} to {@code target}, checking its size and SHA-256 against
     * {@code part} (the manifest that references it) and fsyncing it. {@code null} when it matches; otherwise why not
     * (the copy is deleted).
     */
    private static String copyEntryPart(StateHistorySource from, StateHistorySnapshot.EntryPart part, Path target)
            throws IOException {
        if (from.entrySize(part.name()) < 0) {
            return "the source does not hold it";
        }
        Files.createDirectories(target.getParent());
        Files.copy(from.entryFile(part.name()), target, StandardCopyOption.REPLACE_EXISTING);
        long size = Files.size(target);
        if (size != part.bytes()) {
            Files.deleteIfExists(target);
            return "the source's copy has " + size + " bytes, not the " + part.bytes() + " the manifest lists";
        }
        if (!StateHistorySegment.sha256Hex(target).equals(part.sha256())) {
            Files.deleteIfExists(target);
            return "the source's copy does not match the manifest's SHA-256";
        }
        StateHistorySegment.fsync(target);
        return null;
    }

    /**
     * D9 (r16a): restores in place every entry part a readable local snapshot manifest references that is missing or
     * fails its checksum, fetched from the source by name and checked against the local manifest's size and SHA-256.
     */
    private static void restoreEntryParts(Request request, StateHistorySegment.ChainIdentity chain,
                                          Consumer<String> progress, List<String> restored, List<String> unrestored)
            throws IOException {
        LocalStateHistorySource local = new LocalStateHistorySource(request.archive());
        StateHistoryArchiveView view = StateHistoryArchiveView.scan(local, chain);
        List<String> names = new ArrayList<>();
        view.snapshots().forEach(snapshot -> names.add(snapshot.name()));
        view.incompleteSnapshots().forEach(snapshot -> names.add(snapshot.name()));
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String name : names) {
            List<StateHistorySnapshot.EntryPart> parts;
            try {
                parts = StateHistoryArchiveView.entryParts(local, name,
                        StateHistorySnapshot.parseName(name).orElseThrow()[0]);
            } catch (StateHistoryRefusal unreadable) {
                continue;
            }
            for (StateHistorySnapshot.EntryPart part : parts) {
                if (!seen.add(part.name()) || entryPartIntact(request.archive(), part)) {
                    continue;
                }
                progress.accept("restoring entry part " + part.path() + ", which snapshot " + name + " references");
                Path entries = entriesDirectory(request.archive());
                Path temporary = entries.resolve(StateHistorySnapshot.TEMP_PREFIX + "import-" + part.name() + "-"
                        + System.nanoTime());
                String why;
                try {
                    why = copyEntryPart(request.from(), part, temporary);
                    if (why == null) {
                        Files.move(temporary, entries.resolve(part.name()), StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                        StateHistorySegment.fsync(entries);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
                if (why == null) {
                    restored.add(part.path());
                } else {
                    unrestored.add(part.path() + ": " + why);
                }
            }
        }
    }

    /**
     * Stages the entry parts {@code snapshot} (of the source) references that the archive lacks or holds damaged into
     * {@code staging/entries/}, each checked against the snapshot's manifest; a refusal names the part.
     */
    private static void stageEntryParts(Request request, Path staging, StateHistoryArchiveView.Snapshot snapshot,
                                        Map<String, Path> staged) throws IOException, StateHistoryRefusal {
        for (StateHistorySnapshot.EntryPart part : StateHistoryArchiveView.entryParts(request.from(),
                snapshot.name(), snapshot.height())) {
            if (staged.containsKey(part.name()) || entryPartIntact(request.archive(), part)) {
                continue;
            }
            Path target = staging.resolve(StateHistorySnapshot.ENTRIES).resolve(part.name());
            String why = copyEntryPart(request.from(), part, target);
            if (why != null) {
                throw new StateHistoryRefusal(snapshot.height(), "entry part " + part.path() + ", which snapshot "
                        + snapshot.name() + " references: " + why, part.path());
            }
            staged.put(part.name(), target);
        }
    }

    /**
     * What the node's archive holds, read as its own readers read it: the objects of this chain whose files are all
     * present at their manifest sizes, and the names of directories that are there but incomplete or unreadable. An
     * object of another chain refuses the import: the directory is not this chain's archive.
     */
    private record LocalState(java.util.Set<String> present, java.util.Set<String> incomplete) {
        static LocalState scan(Path archive, StateHistorySegment.ChainIdentity chain) throws IOException {
            LocalStateHistorySource source = new LocalStateHistorySource(archive);
            java.util.Set<String> present = new java.util.HashSet<>();
            java.util.Set<String> incomplete = new java.util.HashSet<>();
            for (StateHistorySource.Kind kind : StateHistorySource.Kind.values()) {
                for (String name : source.names(kind)) {
                    boolean named = kind == StateHistorySource.Kind.SEGMENT
                            ? StateHistorySegment.parseName(name).isPresent()
                            : StateHistorySnapshot.parseName(name).isPresent();
                    if (!named) {
                        continue;
                    }
                    StateHistorySegment.ChainIdentity owner;
                    try {
                        byte[] bytes = source.manifest(kind, name);
                        owner = kind == StateHistorySource.Kind.SEGMENT
                                ? StateHistorySegment.readManifest(name, bytes).chain()
                                : StateHistorySnapshot.readManifest(name, bytes).chain();
                    } catch (IOException | RuntimeException unreadable) {
                        incomplete.add(kind.directory() + "/" + name);
                        continue;
                    }
                    if (!owner.equals(chain)) {
                        throw new Refused(archive + " holds " + kind.directory() + "/" + name + " of chain "
                                + owner.chainId() + " (genesis " + owner.genesisId() + "): it is not the archive "
                                + "of " + chain.chainId() + "; give the node's own archive directory");
                    }
                }
            }
            StateHistoryArchiveView view = StateHistoryArchiveView.scan(source, chain);
            view.segments().forEach(segment -> present.add(StateHistorySource.Kind.SEGMENT.directory() + "/"
                    + segment.name()));
            view.snapshots().forEach(snapshot -> present.add(StateHistorySource.Kind.SNAPSHOT.directory() + "/"
                    + snapshot.name()));
            for (StateHistorySource.Kind kind : StateHistorySource.Kind.values()) {
                for (String name : source.names(kind)) {
                    String key = kind.directory() + "/" + name;
                    if (!present.contains(key)) {
                        incomplete.add(key);
                    }
                }
            }
            return new LocalState(present, incomplete);
        }

        boolean present(StateHistorySource.Kind kind, String name) {
            return present.contains(kind.directory() + "/" + name);
        }

        /** Refuses when a directory of this name is in the archive but is not complete: the tool deletes nothing. */
        void requireAbsent(StateHistorySource.Kind kind, String name) throws Refused {
            if (incomplete.contains(kind.directory() + "/" + name)) {
                throw new Refused(kind.directory() + "/" + name + " is in the archive but incomplete or unreadable: "
                        + "move it out of the archive, then run import again (the tool never deletes node data)");
            }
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
