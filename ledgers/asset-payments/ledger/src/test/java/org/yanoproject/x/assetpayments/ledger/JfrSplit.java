package org.yanoproject.x.assetpayments.ledger;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-071 T1: the JFR split of run 7, measured in-process. Execution samples of block work (a stack through the block
 * applier, or a pool worker inside the MPF batch update) are classified by the frames on their stack:
 * <ul>
 *   <li>{@code stateRoot}: the candidate's flush (the trie update and root computation), or an MPF batch worker;</li>
 *   <li>{@code blake2b}: of those, samples inside a Blake2b digest;</li>
 *   <li>{@code stateReads}: a candidate read that went to the trie, or a read-ahead fill;</li>
 *   <li>{@code signatures}: Ed25519 verification, for reference.</li>
 * </ul>
 * Shares are of block-work samples, the in-process analogue of run 7's "engine time".
 */
final class JfrSplit {
    private static final String CANDIDATE = "MpfAuthenticatedStateBackend$MpfCandidate";

    private JfrSplit() {
    }

    static Session start() throws IOException, ParseException {
        Recording recording = new Recording(Configuration.getConfiguration("profile"));
        recording.start();
        return new Session(recording);
    }

    static final class Session {
        private final Recording recording;

        private Session(Recording recording) {
            this.recording = recording;
        }

        Map<String, Object> stopAndSplit(Path file) throws IOException {
            recording.stop();
            recording.dump(file);
            recording.close();
            return split(file);
        }
    }

    static Map<String, Object> split(Path file) throws IOException {
        long all = 0;
        long block = 0;
        long stateRoot = 0;
        long blake2b = 0;
        long stateReads = 0;
        long signatures = 0;
        for (RecordedEvent event : RecordingFile.readAllEvents(file)) {
            if (!"jdk.ExecutionSample".equals(event.getEventType().getName()) || event.getStackTrace() == null) {
                continue;
            }
            all++;
            List<RecordedFrame> frames = event.getStackTrace().getFrames();
            boolean applier = false;
            boolean mpf = false;
            boolean flush = false;
            boolean read = false;
            boolean hash = false;
            boolean signature = false;
            for (RecordedFrame frame : frames) {
                if (frame.getMethod() == null || frame.getMethod().getType() == null) {
                    continue;
                }
                String type = frame.getMethod().getType().getName();
                String method = frame.getMethod().getName();
                applier |= type.endsWith(".FxBlockApplier");
                mpf |= type.startsWith("com.bloxbean.cardano.vds.mpf.");
                flush |= type.endsWith(CANDIDATE) && ("flush".equals(method) || "applyBatch".equals(method));
                read |= (type.endsWith(CANDIDATE) && "get".equals(method))
                        || (type.endsWith(CANDIDATE + "$Prefetch") && "fill".equals(method));
                hash |= type.contains("Blake2b");
                signature |= type.contains("Ed25519");
            }
            if (!applier && !mpf) {
                continue; // neither the block applier's thread nor a pool worker inside the trie
            }
            block++;
            if (read) {
                stateReads++;
            } else if (flush || !applier) {
                stateRoot++;
                if (hash) {
                    blake2b++;
                }
            }
            if (signature) {
                signatures++;
            }
        }
        Map<String, Object> split = new LinkedHashMap<>();
        split.put("file", file.toString());
        split.put("executionSamples", all);
        split.put("blockWorkSamples", block);
        split.put("stateRootShare", share(stateRoot, block));
        split.put("blake2bInStateRootShare", share(blake2b, block));
        split.put("stateReadShare", share(stateReads, block));
        split.put("ed25519Share", share(signatures, block));
        return split;
    }

    private static double share(long part, long whole) {
        return whole == 0 ? 0 : Math.round(10_000.0 * part / whole) / 10_000.0;
    }
}
