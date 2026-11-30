package net.anixty.ticksight.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Inspects class resources on demand. Resource bytes are only hints until compared with JVM input. */
public final class LocationsCache {
    private static final int MAX_ENTRIES = 65_536;
    private static final long SLICE_LIMIT = 10_000_000L;
    private static final Map<Class<?>, String> EMPTY = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile LocationsCache current;

    private static final long CHECKPOINT_SECONDS = 5;
    private static final long RETRY_SECONDS = 30;
    private static final Object WRITE_LOCK = new Object();
    private static final ScheduledThreadPoolExecutor CHECKPOINTS = new ScheduledThreadPoolExecutor(1, work -> {
        var thread = new Thread(work, "TickSight locations cache checkpoint");
        thread.setDaemon(true);
        return thread;
    });

    static {
        CHECKPOINTS.setRemoveOnCancelPolicy(true);
    }

    /** One writer per destination. No snapshots or disk operations run in a transform callback. */
    static final class Checkpoint {
        private final Path destination;
        private ScheduledFuture<?> scheduled;
        private long ticket;
        private long dirtyGeneration;
        private long savedGeneration;
        private boolean writing;
        private boolean urgent;
        private boolean reportedFailure;

        Checkpoint(Path destination) { this.destination = destination; }

        synchronized void dirty() {
            dirtyGeneration++;
            if (!writing && scheduled == null) schedule(CHECKPOINT_SECONDS);
        }

        synchronized void flush() {
            if (dirtyGeneration == savedGeneration) return;
            if (writing) {
                urgent = true;
                return;
            }
            if (scheduled != null) scheduled.cancel(false);
            schedule(0);
        }

        private void schedule(long delay) {
            long request = ++ticket;
            scheduled = CHECKPOINTS.schedule(() -> write(request), delay, TimeUnit.SECONDS);
        }

        private void write(long request) {
            long generation;
            synchronized (this) {
                if (request != ticket) return;
                scheduled = null;
                writing = true;
                urgent = false;
                generation = dirtyGeneration;
            }
            boolean successful = false;
            try {
                persist(destination);
                successful = true;
            } catch (IOException | RuntimeException failure) {
                if (!reportedFailure)
                    System.err.println("[TickSight] Could not save the Locations cache; will retry: " + failure);
            } finally {
                synchronized (this) {
                    writing = false;
                    reportedFailure = !successful;
                    if (successful) savedGeneration = generation;
                    if (dirtyGeneration != savedGeneration)
                        schedule(successful ? (urgent ? 0 : CHECKPOINT_SECONDS) : RETRY_SECONDS);
                }
            }
        }
    }

    private record Hint(String name, String digest) {}

    static final class Index {
        private final Set<Hint> empty;
        private final Set<String> names;

        private Index(Set<Hint> empty) {
            this.empty = empty;
            var names = new HashSet<String>();
            for (Hint entry : empty) names.add(entry.name());
            this.names = Set.copyOf(names);
        }

        static Index read(Path file) {
            if (file == null || !Files.isRegularFile(file)) return new Index(Set.of());
            var empty = new HashSet<Hint>();
            try (var reader = Files.newBufferedReader(file)) {
                if (Files.size(file) > 64L * 1024 * 1024 || !LocationsIndex.FORMAT.equals(reader.readLine())) return new Index(Set.of());
                String rules = "rules-sha256" + (char) 9 + LocationsIndex.rulesHash();
                boolean compatible = false;
                for (String row; empty.size() < MAX_ENTRIES && (row = reader.readLine()) != null;) {
                    if (row.equals(rules)) compatible = true;
                    if (!row.startsWith("class" + (char) 9)) continue;
                    String[] fields = row.split(Character.toString(9), 6);
                    if (fields.length == 6 && fields[3].equals("EMPTY") && fields[4].length() == 64
                            && fields[5].equals(LocationsIndex.entryHash(fields[2], fields[3], fields[4])))
                        empty.add(new Hint(fields[2], fields[4]));
                }
                return new Index(compatible ? Set.copyOf(empty) : Set.of());
            } catch (IOException | RuntimeException unavailable) {
                return new Index(Set.of());
            }
        }

        boolean contains(String name, String digest) {
            return !empty.isEmpty() && empty.contains(new Hint(name, digest));
        }

        boolean mayContain(String name) { return names.contains(name); }
    }

    public record Status(String state, int examined, int empty, int remaining) {}

    private volatile Status status = new Status("running", 0, 0, 0);
    private long credit;
    private boolean stopped;
    private boolean paused;

    private LocationsCache() {}

    public static synchronized LocationsCache start(Class<?> anchor, Path destination) {
        AgentSession.checkJvmRunning();
        if (current != null && current.status.state().equals("running")) return current;
        var job = new LocationsCache();
        current = job;
        var worker = new Thread(() -> job.run(anchor, destination), "TickSight locations cache");
        worker.setDaemon(true);
        worker.start();
        return job;
    }

    public Status status() { return status; }

    public synchronized void stop() {
        stopped = true;
        notifyAll();
    }

    public synchronized void grant(long nanos, long maximum, boolean suspended) {
        if (stopped) return;
        paused = suspended;
        if (paused || nanos <= 0) credit = Math.min(credit, 0);
        else {
            // Keep enough credit for a bounded step at fractional grants.
            long ceiling = Math.min(SLICE_LIMIT, Math.max(1, Math.min(SLICE_LIMIT, maximum)) * 4);
            credit = Math.min(ceiling, credit + Math.min(nanos, ceiling));
        }
        notifyAll();
    }

    private synchronized boolean await() throws InterruptedException {
        while (!stopped && (paused || credit <= 0)) wait();
        return !stopped;
    }

    private synchronized void charge(long nanos) {
        credit = Math.max(-SLICE_LIMIT, credit - nanos);
    }

    private void run(Class<?> anchor, Path destination) {
        int examined = 0;
        int empty = 0;
        int total = 0;
        try {
            if (!await()) {
                status = new Status("stopped", 0, 0, 0);
                return;
            }
            long start = System.nanoTime();
            var persisted = Index.read(destination);
            var selector = new AgentSession(false, true, 0).transformer();
            selector.limitTo(anchor);
            Class<?>[] classes = AgentSession.loadedClasses();
            var eligible = java.util.Arrays.stream(classes).filter(selector::eligible).toList();
            total = eligible.size();
            charge(System.nanoTime() - start);
            for (Class<?> type : eligible) {
                if (!await()) {
                    persist(destination);
                    status = new Status("stopped", examined, empty, total - examined);
                    return;
                }
                start = System.nanoTime();
                if (EMPTY.containsKey(type) || inspect(type, persisted)) empty++;
                status = new Status("running", ++examined, empty, total - examined);
                charge(System.nanoTime() - start);
            }
            persist(destination);
            status = new Status("done", examined, empty, 0);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status = new Status("stopped", examined, empty, total - examined);
        } catch (IOException | RuntimeException | LinkageError failure) {
            status = new Status("failed", examined, empty, total - examined);
            System.err.println("[TickSight] Locations cache failed: " + failure);
        }
    }

    private static void persist(Path destination) throws IOException {
        synchronized (WRITE_LOCK) { persistLocked(destination); }
    }

    private static void persistLocked(Path destination) throws IOException {
        if (destination == null) return;
        var snapshot = new HashSet<Hint>(Index.read(destination).empty);
        synchronized (EMPTY) {
            EMPTY.forEach((type, digest) -> {
                if (type != null && snapshot.size() < MAX_ENTRIES)
                    snapshot.add(new Hint(type.getName().replace('.', '/'), digest));
            });
        }
        Path pending = Files.createTempFile(destination.toAbsolutePath().getParent(), ".locations-", ".tmp");
        try {
            try (var out = Files.newBufferedWriter(pending)) {
                out.write(LocationsIndex.FORMAT);
                out.newLine();
                LocationsIndex.line(out, "rules-sha256", LocationsIndex.rulesHash());
                for (Hint entry : snapshot) LocationsIndex.classLine(out, "", entry.name(), "EMPTY", entry.digest());
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static boolean inspect(Class<?> type, Index persisted) {
        if (EMPTY.size() >= MAX_ENTRIES) return false;
        String name = type.getName().replace('.', '/');
        try (var in = type.getResourceAsStream("/" + name + ".class")) {
            if (in == null) return false;
            byte[] bytes = in.readNBytes(LocationsIndex.MAX_CLASS_BYTES + 1);
            if (bytes.length > LocationsIndex.MAX_CLASS_BYTES) return false;
            String digest = LocationsIndex.hash(bytes);
            if (!persisted.contains(name, digest) && CallTraceTransformer.matchLocations(bytes) != CallTraceTransformer.Match.EMPTY)
                return false;
            EMPTY.put(type, digest);
            return true;
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static boolean matchesEmpty(Class<?> type, String name, byte[] bytes, Index index, Index persisted) {
        String hint = EMPTY.get(type);
        if (hint == null && !index.mayContain(name) && !persisted.mayContain(name)) return false;
        String digest = LocationsIndex.hash(bytes);
        return digest.equals(hint) || index.contains(name, digest) || persisted.contains(name, digest);
    }

    static boolean rememberEmpty(Class<?> type, byte[] bytes) {
        if (EMPTY.size() >= MAX_ENTRIES) return false;
        String digest = LocationsIndex.hash(bytes);
        synchronized (EMPTY) {
            String previous = EMPTY.get(type);
            if (digest.equals(previous) || (previous == null && EMPTY.size() >= MAX_ENTRIES)) return false;
            EMPTY.put(type, digest);
            return true;
        }
    }
}
