package net.anixty.ticksight.server;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/** Loads the mod's own agent into this JVM on demand. */
public final class AgentAccess {
    private static final String RECORDER = "net.anixty.ticksight.agent.CallRecorder";
    private static final String RESOURCE_DIR = "/META-INF/ticksight/";
    private static final int API_VERSION = 26;
    private static final int MAX_AGENT_BYTES = 2 * 1024 * 1024;

    public enum State {
        READY, ABSENT, INCOMPATIBLE, UNAVAILABLE, MISSING_ATTACH, SELF_DENIED, ATTACH_DISABLED,
        DYNAMIC_DENIED, PAYLOAD_FAILED, FAILED, CANCELLED
    }

    private AgentAccess() {}

    public static void beginJvmShutdown() {
        try {
            Class<?> recorder = Class.forName(RECORDER, false, null);
            AgentAccess.class.getModule().addReads(recorder.getModule());
            recorder.getMethod("beginJvmShutdown").invoke(null);
        } catch (ClassNotFoundException | NoSuchMethodException absent) {
            // The optional agent is absent or an older agent was rejected at startup.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            System.err.println("[TickSight] Could not mark JVM shutdown in the agent: " + error);
        }
    }

    public static State inspect() {
        Class<?> recorder;
        try {
            recorder = Class.forName(RECORDER, false, null);
        } catch (ClassNotFoundException absent) {
            return State.ABSENT;
        } catch (SecurityException blocked) {
            return State.UNAVAILABLE;
        } catch (LinkageError broken) {
            return State.INCOMPATIBLE;
        }
        try {
            AgentAccess.class.getModule().addReads(recorder.getModule());
            if (!Integer.valueOf(API_VERSION).equals(recorder.getMethod("apiVersion").invoke(null)))
                return State.INCOMPATIBLE;
            return Boolean.TRUE.equals(recorder.getMethod("isInstalled").invoke(null)) ? State.READY : State.UNAVAILABLE;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return State.INCOMPATIBLE;
        }
    }

    public static State attach(BooleanSupplier cancelled) {
        State existing = inspect();
        if (existing != State.ABSENT) return existing;
        if (cancelled.getAsBoolean()) return State.CANCELLED;

        Class<?> vm;
        try {
            Module attach = ModuleLayer.boot().findModule("jdk.attach").orElseThrow(ClassNotFoundException::new);
            AgentAccess.class.getModule().addReads(attach);
            vm = Class.forName("com.sun.tools.attach.VirtualMachine", false, attach.getClassLoader());
        } catch (ClassNotFoundException | LinkageError error) {
            return State.MISSING_ATTACH;
        } catch (RuntimeException error) {
            return attachFailure(error);
        }

        Path directory;
        try {
            directory = Files.createTempDirectory("ticksight-agent-");
        } catch (IOException | RuntimeException error) {
            return payloadFailure(error);
        }
        Path jar = directory.resolve("agent.jar");
        boolean retained = false;
        try {
            try {
                extractVerifiedAgent(jar);
            } catch (Exception error) {
                return payloadFailure(error);
            }
            if (cancelled.getAsBoolean()) return State.CANCELLED;
            Object connection = vm.getMethod("attach", String.class).invoke(null, Long.toString(ProcessHandle.current().pid()));
            try {
                if (cancelled.getAsBoolean()) return State.CANCELLED;
                existing = inspect();
                if (existing != State.ABSENT) return existing;
                // The JVM may retain this file for subsequent bootstrap class loads.
                directory.toFile().deleteOnExit();
                jar.toFile().deleteOnExit();
                retained = true;
                vm.getMethod("loadAgent", String.class).invoke(connection, jar.toString());
            } finally {
                try {
                    vm.getMethod("detach").invoke(connection);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    System.err.println("[TickSight] Could not close the Attach API connection: " + error);
                }
            }
            State result = inspect();
            return result == State.ABSENT ? State.UNAVAILABLE : result;
        } catch (Exception | LinkageError | InternalError error) {
            State failed = attachFailure(error instanceof InvocationTargetException invocation ? invocation.getCause() : error);
            if (failed == State.DYNAMIC_DENIED) retained = false;
            return failed;
        } finally {
            if (!retained) {
                try {
                    Files.deleteIfExists(jar);
                    Files.deleteIfExists(directory);
                } catch (IOException | SecurityException error) {
                    System.err.println("[TickSight] Could not clean the temporary agent directory: " + error);
                }
            }
        }
    }

    private static void extractVerifiedAgent(Path jar) throws Exception {
        byte[] payload;
        byte[] digest;
        try (var input = AgentAccess.class.getResourceAsStream(RESOURCE_DIR + "agent.jar");
             var checksum = AgentAccess.class.getResourceAsStream(RESOURCE_DIR + "agent.sha256")) {
            if (input == null || checksum == null) throw new IOException("Embedded agent resources are missing");
            payload = input.readNBytes(MAX_AGENT_BYTES + 1);
            digest = HexFormat.of().parseHex(new String(checksum.readNBytes(80), StandardCharsets.US_ASCII).strip());
        }
        if (payload.length > MAX_AGENT_BYTES || !MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(payload)))
            throw new IOException("Embedded agent SHA-256 does not match");
        Files.write(jar, payload, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
    }

    private static State payloadFailure(Throwable error) {
        System.err.println("[TickSight] Could not extract the bundled agent: " + error);
        return State.PAYLOAD_FAILED;
    }

    private static State attachFailure(Throwable error) {
        System.err.println("[TickSight] Java self-attach failed: " + error);
        String description = error.toString().toLowerCase(Locale.ROOT);
        if (description.contains("attach to current vm") || description.contains("allowattachself")) return State.SELF_DENIED;
        if (description.contains("enabledynamicagentloading") || description.contains("dynamic agent loading is not enabled"))
            return State.DYNAMIC_DENIED;
        if (description.contains("attachnotsupportedexception") || description.contains("disableattachmechanism"))
            return State.ATTACH_DISABLED;
        return State.FAILED;
    }
}
