package net.anixty.ticksight.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/** Bounded ordering hints for a later prepare. A matching class is always submitted to the JVM. */
final class RetryHints {
    private static final String FORMAT = "ticksight-retransform-retries-v1";
    private static final int LIMIT = 2048;
    private final Map<String, String> entries = new HashMap<>();
    private Path file;
    private String rules;
    private boolean dirty;

    RetryHints(Path directory) {
        if (directory == null) return;
        try {
            if ("false".equalsIgnoreCase(System.getProperty("ticksight.agent.persistRetryHints"))) return;
            file = directory.resolve("ticksight-retransform-retries.cache");
            rules = LocationsIndex.rulesHash();
            if (!Files.isRegularFile(file) || Files.size(file) > (1 << 20)) return;
            try (var reader = Files.newBufferedReader(file)) {
                if (!FORMAT.equals(reader.readLine())) return;
                String header = reader.readLine();
                // These rows only determine which identities are retried in isolation.
                // Even across a rules update every candidate goes through the real JVM.
                if (header == null || !header.matches("rules-sha256\t[0-9a-f]{64}")) return;
                String row;
                while ((row = reader.readLine()) != null) {
                    String[] parts = row.split("\t", -1);
                    if (entries.size() >= LIMIT || parts.length != 6 || !parts[0].equals("class")
                            || !parts[3].equals("RETRY") || parts[4].length() != 64
                            || !parts[5].equals(LocationsIndex.entryHash(parts[2], parts[3], parts[4]))) {
                        entries.clear();
                        return;
                    }
                    entries.put(parts[2], parts[4]);
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            entries.clear();
            file = null;
        }
    }

    private static String scope(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) return null;
            String identity = type.getClassLoader().getClass().getName() + "\n" + type.getModule().getName()
                    + "\n" + source.getLocation().toExternalForm();
            return LocationsIndex.hash(identity.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    boolean contains(Class<?> type) {
        String previous = entries.get(type.getName());
        return previous != null && previous.equals(scope(type));
    }

    void rejected(Class<?> type) {
        if (file == null || entries.size() >= LIMIT && !entries.containsKey(type.getName())) return;
        String stamp = scope(type);
        if (stamp != null && !stamp.equals(entries.put(type.getName(), stamp))) dirty = true;
    }

    void accepted(Class<?>[] types) {
        if (entries.isEmpty()) return;
        for (Class<?> type : types) {
            if (contains(type)) {
                entries.remove(type.getName());
                dirty = true;
            }
        }
    }

    void save() {
        if (!dirty || file == null) return;
        try {
            Path temp = Files.createTempFile(file.getParent(), ".retransform-retries-", ".tmp");
            try {
                try (var out = Files.newBufferedWriter(temp)) {
                    out.write(FORMAT);
                    out.newLine();
                    LocationsIndex.line(out, "rules-sha256", rules);
                    for (var entry : entries.entrySet())
                        LocationsIndex.classLine(out, "", entry.getKey(), "RETRY", entry.getValue());
                }
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unavailable) {
            System.err.println("[TickSight] Could not store retransformation retry hints: " + unavailable);
        }
    }
}
