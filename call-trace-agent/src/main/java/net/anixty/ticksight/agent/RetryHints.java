package net.anixty.ticksight.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/** Optional hints for choosing the next check. A hint never proves that a class has no hooks. */
final class RetryHints {
    private enum Kind {
        RETRANSFORM("ticksight-retransform-retries", "RETRY", "ticksight.agent.persistRetryHints"),
        SCHEMA("ticksight-schema-failures", "CHECK_BYTECODE", "ticksight.agent.persistSchemaHints");

        final String fileName, format, action, property;
        Kind(String name, String action, String property) {
            this.fileName = name + ".cache";
            this.format = name + "-v1";
            this.action = action;
            this.property = property;
        }
    }

    private static final int LIMIT = 2048;
    private final Map<String, String> entries = new HashMap<>();
    private final Kind kind;
    private Path file;
    private String rules;
    private boolean dirty;

    RetryHints(Path directory) {
        this(directory, Kind.RETRANSFORM);
    }

    static RetryHints schemaFailures(Path directory) {
        return new RetryHints(directory, Kind.SCHEMA);
    }

    private RetryHints(Path directory, Kind kind) {
        this.kind = kind;
        if (directory == null) return;
        try {
            if ("false".equalsIgnoreCase(System.getProperty(kind.property))) return;
            file = directory.resolve(kind.fileName);
            rules = LocationsIndex.rulesHash();
            if (!Files.isRegularFile(file) || Files.size(file) > (1 << 20)) return;
            try (var reader = Files.newBufferedReader(file)) {
                if (!kind.format.equals(reader.readLine())) return;
                String header = reader.readLine();
                if (header == null || !header.matches("rules-sha256\t[0-9a-f]{64}")) return;
                if (kind == Kind.SCHEMA && !header.equals("rules-sha256\t" + rules)) return;
                String row;
                while ((row = reader.readLine()) != null) {
                    String[] parts = row.split("\t", -1);
                    if (entries.size() >= LIMIT || parts.length != 6 || !parts[0].equals("class")
                            || !parts[3].equals(kind.action) || parts[4].length() != 64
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

    private String scope(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            String location = source == null || source.getLocation() == null ? "" : source.getLocation().toExternalForm();
            String identity = type.getClassLoader().getClass().getName() + "\n" + type.getModule().getName()
                    + "\n" + location;
            if (kind == Kind.SCHEMA) {
                // Only read the owner's own resource, on a failed scan or a candidate cache hit.
                // Resource bytes identify the hint; only the live JVM callback decides hook coverage.
                String resource = "/" + type.getName().replace('.', '/') + ".class";
                try (var in = type.getResourceAsStream(resource)) {
                    if (in != null) {
                        byte[] bytes = in.readNBytes(LocationsIndex.MAX_CLASS_BYTES + 1);
                        if (bytes.length > LocationsIndex.MAX_CLASS_BYTES || bytes.length == 0) return null;
                        identity += "\n" + LocationsIndex.hash(bytes);
                    } else if (location.isEmpty()) return null;
                }
            } else if (location.isEmpty()) return null;
            return LocationsIndex.hash(identity.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return null;
        } catch (Error error) {
            AgentSession.propagateUnlessClassLoadRejection(error);
            return null;
        }
    }

    synchronized boolean contains(Class<?> type) {
        String previous = entries.get(type.getName());
        return previous != null && previous.equals(scope(type));
    }

    synchronized boolean rejected(Class<?> type) {
        if (file == null || entries.size() >= LIMIT && !entries.containsKey(type.getName())) return false;
        String stamp = scope(type);
        if (stamp == null || stamp.equals(entries.put(type.getName(), stamp))) return false;
        dirty = true;
        return true;
    }

    synchronized void accepted(Class<?>[] types) {
        if (entries.isEmpty()) return;
        for (Class<?> type : types) {
            if (contains(type)) {
                entries.remove(type.getName());
                dirty = true;
            }
        }
    }

    synchronized void save() {
        if (!dirty || file == null) return;
        try {
            Path temp = Files.createTempFile(file.getParent(), ".retransform-retries-", ".tmp");
            try {
                try (var out = Files.newBufferedWriter(temp)) {
                    out.write(kind.format);
                    out.newLine();
                    LocationsIndex.line(out, "rules-sha256", rules);
                    for (var entry : entries.entrySet())
                        LocationsIndex.classLine(out, "", entry.getKey(), kind.action, entry.getValue());
                }
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                dirty = false;
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unavailable) {
            System.err.println("[TickSight] Could not store " + kind.fileName + ": " + unavailable);
        }
    }
}
