package net.anixty.ticksight.agent;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.jar.JarFile;

/** Builds a portable inventory of raw inputs. Entries never authorize a JVM skip. */
public final class LocationsIndex {
    static final int MAX_CLASS_BYTES = 8 * 1024 * 1024;
    static final String FORMAT = "ticksight-locations-index-v3";

    private LocationsIndex() {}

    public static void main(String[] args) throws IOException {
        if (args.length < 4) {
            System.err.println("Usage: java -jar <agent.jar> <index> <game-version> <loader-version> <jar-or-config>...");
            System.exit(2);
        }
        Path destination = Path.of(args[0]).toAbsolutePath();
        Path temporary = Files.createTempFile(destination.getParent(), ".locations-", ".tmp");
        try {
            try (var out = Files.newBufferedWriter(temporary)) {
                out.write(FORMAT);
                out.newLine();
                line(out, "game", args[1]);
                line(out, "loader", args[2]);
                line(out, "rules-sha256", rulesHash());
                for (int i = 3; i < args.length; i++) inventory(Path.of(args[i]), out);
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException error) {
                throw new IOException("The index destination does not support atomic replacement", error);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static String rulesHash() throws IOException {
        var hash = digest();
        for (Class<?> rules : new Class<?>[]{CallTraceTransformer.class, ListenerRelay.class, LocationSymbols.class, SpatialContracts.class,
                FaceSlotHosts.class, OwnedFaceMembers.class, EntityDispatchLoop.class, RegistryPortHosts.class, RegistryPortLoop.class,
                BlockContact.class, SidedStateDispatch.class, PositionedNodes.class, FreshTransfer.class,
                ServiceDispatch.class, SubscriberRules.class, SubscriberRegistry.class}) {
            try (var in = rules.getResourceAsStream(rules.getSimpleName() + ".class")) {
                if (in == null) throw new IOException("Missing rule class " + rules.getName());
                update(hash, in);
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static void inventory(Path path, BufferedWriter out) throws IOException {
        var hash = digest();
        try (var in = Files.newInputStream(path)) {
            update(hash, in);
        }
        String fingerprint = HexFormat.of().formatHex(hash.digest());
        line(out, "input", fingerprint, path.getFileName().toString());
        if (!path.getFileName().toString().endsWith(".jar")) return;

        try (var jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            var entries = jar.versionedStream().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class")) continue;
                try (var in = jar.getInputStream(entry)) {
                    byte[] bytes = in.readNBytes(MAX_CLASS_BYTES + 1);
                    var match = bytes.length <= MAX_CLASS_BYTES ? CallTraceTransformer.matchLocations(bytes)
                            : CallTraceTransformer.Match.UNKNOWN;
                    classLine(out, fingerprint, name.substring(0, name.length() - 6), match.name(), hash(bytes));
                }
            }
        }
    }

    static String hash(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void update(MessageDigest hash, InputStream in) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        for (int count; (count = in.read(buffer)) != -1; ) hash.update(buffer, 0, count);
    }

    static String entryHash(String name, String match, String digest) {
        return hash((name + (char) 9 + match + (char) 9 + digest).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static void classLine(BufferedWriter out, String source, String name, String match, String digest) throws IOException {
        line(out, "class", source, name, match, digest, entryHash(name, match, digest));
    }

    static void line(BufferedWriter out, String... columns) throws IOException {
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) out.write('	');
            out.write(columns[i].chars().anyMatch(c -> c == 9 || c == 10 || c == 13)
                    ? java.util.Base64.getUrlEncoder().encodeToString(columns[i].getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    : columns[i]);
        }
        out.newLine();
    }
}
