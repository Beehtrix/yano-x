package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 D7: the offline cutover tool reads stopped stores only. A store another process holds open (a node the
 * operator forgot to stop) is refused, because a read-only RocksDB open alone does not take the store's LOCK.
 */
@Timeout(120)
class CutoverStoreLockTest {
    private static final String KEY = "ab".repeat(32);

    @TempDir
    Path directory;

    @Test
    void storeOpenInAnotherProcessIsRefusedAndAStoppedOneIsRead() throws Exception {
        Path store = directory.resolve("chain");
        new AppLedgerStore(store.toString(), NOPLogger.NOP_LOGGER, TestStateCommitments.MPF).close();

        Process holder = new ProcessBuilder(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), HoldStoreOpen.class.getName(), store.toString()))
                .redirectErrorStream(true).start();
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream(),
                    StandardCharsets.UTF_8));
            String line;
            while ((line = output.readLine()) != null && !line.contains("OPEN")) {
                // wait for the holder to open the store read-write
            }
            assertThat(line).as("the holder opened the store").isNotNull();

            assertThatThrownBy(() -> AppChainCutover.report(store, "chain", KEY, BuildIdentity.current()))
                    .hasMessageContaining("is open in a running node");
            // The §8 offline snapshot and sidecar export follow the same rule.
            assertThatThrownBy(() -> AppChainCutover.snapshot(store, directory.resolve("snapshot"), "chain",
                    new AppMessageSigner("11".repeat(32)))).hasMessageContaining("is open in a running node");
            assertThatThrownBy(() -> AppChainCutover.exportSidecar(store, "chain", KEY,
                    directory.resolve("snapshot")))
                    .hasMessageContaining("is open in a running node");
            assertThat(ResyncSidecar.pathFor(store)).doesNotExist();
        } finally {
            holder.destroy();
            holder.waitFor();
        }

        assertThat(AppChainCutover.report(store, "chain", KEY, BuildIdentity.current()).path("tipHeight").asLong())
                .isZero();
    }

    /** Opens a store read-write, as a running node does, and holds it until killed. */
    public static final class HoldStoreOpen {
        public static void main(String[] args) throws Exception {
            AppLedgerStore ledger = new AppLedgerStore(args[0], NOPLogger.NOP_LOGGER, TestStateCommitments.MPF);
            System.out.println("OPEN");
            System.out.flush();
            Thread.sleep(Long.MAX_VALUE);
            ledger.close();
        }
    }
}
