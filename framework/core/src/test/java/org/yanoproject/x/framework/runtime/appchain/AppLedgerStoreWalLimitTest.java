package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class AppLedgerStoreWalLimitTest {

    @Test
    void theStoreOpensWithABoundedTotalWriteAheadLog(@TempDir Path dir) throws Exception {
        try (AppLedgerStore ignored = new AppLedgerStore(dir.toString(),
                LoggerFactory.getLogger(AppLedgerStoreWalLimitTest.class))) {
            // RocksDB persists the options it opened with in an OPTIONS-<n> file beside the data.
        }

        List<Path> optionsFiles;
        try (Stream<Path> files = Files.list(dir)) {
            optionsFiles = files.filter(file -> file.getFileName().toString().startsWith("OPTIONS-")).toList();
        }
        assertThat(optionsFiles).isNotEmpty();
        for (Path options : optionsFiles) {
            assertThat(Files.readAllLines(options))
                    .map(String::strip)
                    .contains("max_total_wal_size=" + AppLedgerStore.MAX_TOTAL_WAL_BYTES);
        }
    }
}
