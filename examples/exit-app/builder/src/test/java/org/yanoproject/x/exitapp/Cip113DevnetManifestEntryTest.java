package org.yanoproject.x.exitapp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The devnet drill's {@code exit-manifest-vault} export ({@code qa/harness/asset-gateway/Cip113Devnet.java}) writes a
 * {@code cip113Vaults[]} entry this builder parses with unknown properties refused ({@link ExitManifest}). Every key
 * the export writes must therefore be a component of the record it lands in, or the exit app cannot start (K2).
 */
class Cip113DevnetManifestEntryTest {
    static final Pattern KEY = Pattern.compile("(?:\\b(vault|shard|refs|deployment)|^\\s*)\\.(?:put|putObject|putArray)"
            + "\\(\"(\\w+)\"");

    static Path drill() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("qa/harness/asset-gateway/Cip113Devnet.java"))) {
            dir = dir.getParent();
        }
        assertThat(dir).as("the repository root").isNotNull();
        return dir.resolve("qa/harness/asset-gateway/Cip113Devnet.java");
    }

    static Set<String> components(Class<?> record) {
        return Arrays.stream(record.getRecordComponents()).map(component -> component.getName())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void everyExportedKeyIsAManifestRecordComponent() throws IOException {
        String source = Files.readString(drill());
        int start = source.indexOf("static void exitManifestVault(");
        int end = source.indexOf("Path temporary", start);
        assertThat(start).isPositive();
        Map<String, Class<?>> records = new LinkedHashMap<>();
        records.put("vault", ExitManifest.Cip113Vault.class);
        records.put("shard", ExitManifest.Shard.class);
        records.put("refs", ExitManifest.Refs.class);
        records.put("deployment", ExitManifest.Cip113Deployment.class);
        records.put("", ExitManifest.ApprovedTuple.class);
        Map<String, Set<String>> written = new LinkedHashMap<>();
        for (String line : source.substring(start, end).split("\n")) {
            Matcher matcher = KEY.matcher(line);
            if (!matcher.find()) continue;
            String target = matcher.group(1) == null ? "" : matcher.group(1);
            written.computeIfAbsent(target, ignored -> new TreeSet<>()).add(matcher.group(2));
        }
        assertThat(written.keySet()).containsExactlyInAnyOrderElementsOf(records.keySet());
        for (Map.Entry<String, Set<String>> entry : written.entrySet()) {
            assertThat(components(records.get(entry.getKey()))).as(entry.getKey().isEmpty() ? "approved tuple"
                    : entry.getKey()).containsAll(entry.getValue());
        }
        assertThat(written.get("deployment")).doesNotContain("controlledThirdPartyLogic");
        assertThat(List.copyOf(written.get(""))).contains("dispatcher", "unfrackingDelegate");
    }
}
