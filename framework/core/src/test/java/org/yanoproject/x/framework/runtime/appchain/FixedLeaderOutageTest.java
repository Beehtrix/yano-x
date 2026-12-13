package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T3: the fixed proposer F (member A) goes down under continuous load for more than {@code 3K} heights, with
 * the protocol's hand-back interval {@code K = 1024}. With the sticky view there is exactly one view change at the
 * failure height and one at every hand-back height, and none elsewhere; every member names the same leader whenever
 * members stand at the same height and view. The run records blocks per minute healthy and with F down; ADR-073 M0
 * recorded the same measurement on the base rule ({@code qa/adr073/m0-baseline.md}).
 *
 * <p>Members run with {@code T = 5 s}, {@code block.interval-ms = 200} and {@code block.min-interval-ms = 0} under
 * continuous load. The figures are written to {@code build/adr073/outage.txt} and recorded in {@code qa/adr073/}.</p>
 */
@Tag(FixedLeaderOutageTest.TAG)
@Timeout(3_600)
class FixedLeaderOutageTest {

    /** Run by {@code :framework:core:adr073OutageTest}, not by {@code test}: one run takes many minutes. */
    static final String TAG = "adr073-outage";
    /** The base round timeout T of these runs. */
    static final long ROUND_TIMEOUT_MS = 5_000;
    static final long BLOCK_INTERVAL_MS = 200;
    /** Heights measured with F healthy. */
    static final int HEALTHY_HEIGHTS = 200;
    static final long K = FixedLeaderRule.HAND_BACK_INTERVAL;

    @TempDir
    Path directory;

    private EngineCluster cluster;
    private ScheduledExecutorService monitor;
    private final List<String> disagreements = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        if (monitor != null) {
            monitor.shutdownNow();
        }
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void fourMembersThresholdThree() throws Exception {
        measure(4, 3);
    }

    @Test
    void threeMembersThresholdTwo() throws Exception {
        measure(3, 2);
    }

    private void measure(int size, int threshold) throws Exception {
        cluster = new EngineCluster(directory, size);
        cluster.threshold = threshold;
        cluster.roundTimeoutMs = ROUND_TIMEOUT_MS;
        cluster.blockIntervalMs = BLOCK_INTERVAL_MS;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.fillExpiresAt = System.currentTimeMillis() / 1_000 + 7_200; // the load outlives the run
        cluster.start();
        cluster.startLoad(200);
        cluster.startTicking(50);
        watchLeaders();

        long warm = 20;
        await("warm-up", 120_000, () -> cluster.engines[B].tipHeight() >= warm);
        await("healthy run", 600_000, () -> cluster.engines[B].tipHeight() >= warm + HEALTHY_HEIGHTS);
        double healthy = cluster.blocksPerMinute(B, warm, warm + HEALTHY_HEIGHTS);

        long before = cluster.engines[B].tipHeight();
        cluster.takeDown(A);
        long end = 3 * K + 2 * K / 3 + before; // past three hand-back heights after the failure
        await("an outage of more than 3K heights", 3_300_000, () -> cluster.engines[B].tipHeight() >= end);
        long h0 = before + 1;
        while (cluster.memberOf(cluster.block(B, h0).proposer()) == A) {
            h0++;
        }
        long last = cluster.engines[B].tipHeight();
        int viewChanges = 0;
        for (long height = h0; height <= last; height++) {
            AppBlock block = cluster.block(B, height);
            long expectedView = height == h0 || height % K == 0 ? 1 : 0;
            assertThat(block.view()).as("view of height %d", height).isEqualTo(expectedView);
            assertThat(cluster.memberOf(block.proposer())).as("proposer of height %d", height).isEqualTo(B);
            viewChanges += block.view() > 0 ? 1 : 0;
        }
        long handBacks = last / K - (h0 - 1) / K;
        assertThat(handBacks).isGreaterThanOrEqualTo(3);
        assertThat(viewChanges).as("one at the failure, one per hand-back height").isEqualTo(1 + handBacks);
        assertThat(disagreements).as("members at one height and view name one leader").isEmpty();
        double down = cluster.blocksPerMinute(B, h0, last);
        record(size, threshold, healthy, down, h0, last, viewChanges);
    }

    /** Samples the members' status: members at the same open height and view must name the same leader (I2). */
    private void watchLeaders() {
        monitor = Executors.newSingleThreadScheduledExecutor();
        monitor.scheduleWithFixedDelay(() -> {
            try {
                int[] up = cluster.upMembers();
                String[] seen = new String[up.length];
                for (int index = 0; index < up.length; index++) {
                    String first = observe(up[index]);
                    String second = observe(up[index]);
                    seen[index] = first.equals(second) ? first : null; // moving: not a stable observation
                }
                for (int index = 1; index < up.length; index++) {
                    if (seen[0] != null && seen[index] != null && sameRound(seen[0], seen[index])
                            && !seen[0].equals(seen[index])) {
                        disagreements.add(seen[0] + " vs " + seen[index]);
                    }
                }
            } catch (RuntimeException stopping) {
                // a member going down
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        monitor.scheduleWithFixedDelay(this::trace, 30, 30, TimeUnit.SECONDS);
    }

    /** Appends each up member's tip, view and leader to {@code build/adr073/progress.txt}, so a stall shows where. */
    private void trace() {
        try {
            StringBuilder line = new StringBuilder(java.time.Instant.now().toString());
            for (int member : cluster.upMembers()) {
                line.append(' ').append(member).append('=').append(cluster.engines[member].tipHeight()).append('/')
                        .append(cluster.currentView(member)).append('/')
                        .append(String.valueOf(cluster.status(member, "leader")), 0, 8);
            }
            Path out = Path.of("build", "adr073", "progress.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, line + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // tracing only
        }
    }

    /** {@code "<open height>/<view>/<leader>"} as {@code member} reports it. */
    private String observe(int member) {
        long tip = cluster.engines[member].tipHeight();
        long view = cluster.currentView(member);
        String leader = (String) cluster.status(member, "leader");
        return cluster.engines[member].tipHeight() == tip && cluster.currentView(member) == view
                ? (tip + 1) + "/" + view + "/" + leader : "moving-" + member + "-" + System.nanoTime();
    }

    private static boolean sameRound(String left, String right) {
        return left.substring(0, left.lastIndexOf('/')).equals(right.substring(0, right.lastIndexOf('/')));
    }

    private static void record(int size, int threshold, double healthy, double down, long h0, long last,
                               int viewChanges) throws IOException {
        String line = String.format(Locale.ROOT, "sticky-view n=%d threshold=%d T=%dms interval=%dms K=%d "
                        + "healthy=%.1f blocks/min down=%.1f blocks/min (heights %d..%d with F down, %d view "
                        + "changes)%n", size, threshold, ROUND_TIMEOUT_MS, BLOCK_INTERVAL_MS, K, healthy, down, h0,
                last, viewChanges);
        System.out.print("ADR-073 " + line);
        Path out = Path.of("build", "adr073", "outage.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
