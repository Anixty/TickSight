package net.anixty.ticksight.agent;

import java.util.ArrayDeque;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Records exact entries and elapsed times on the owning server thread. */
public final class CallRecorder {
    private static final AtomicLong CAPTURES = new AtomicLong();
    private static final Object LIFECYCLE = new Object();
    private static volatile CallRecorder recording;
    private AgentSession session;
    private boolean prepared;
    private final long capture = CAPTURES.incrementAndGet();

    public record Method(String className, String name, String descriptor) {}
    public record Call(int parent, int method, long count, long elapsedNanos,
                       long untracedCalls, long untracedNanos) {}
    public record Tick(int number, List<Call> calls) {}
    public record Result(List<Method> methods, Map<Integer, List<Tick>> targets,
                         int skippedClasses, int skippedMethods) {}
    public record Stop(String reason, int tick, long elapsedNanos, long limit,
                       long reservedBytes, long memoryLimitBytes, long heapAvailableBytes,
                       long heapReserveBytes) {}
    public record Limits(long tickNanos, int maxRepeats, long hardTickNanos, long memoryBytes, long heapReserveBytes) {
        public Limits {
            if (tickNanos <= 0) throw new IllegalArgumentException("The call trace tick limit must be positive");
            if (maxRepeats < -1) throw new IllegalArgumentException("The repeat limit must be -1 or nonnegative");
            if (hardTickNanos <= 0 || memoryBytes <= 0 || heapReserveBytes < 0)
                throw new IllegalArgumentException("Invalid call trace safety budget");
        }
    }
    private record TickWindow(int number, long started, Limits limits) {}

    private final Thread owner = Thread.currentThread();
    private Limits limits;
    private final AtomicReference<Stop> stopped = new AtomicReference<>();
    private final RecordedMethods methods = new RecordedMethods();
    private volatile long reservedBytes;
    private long exportReservedBytes;
    private volatile TickWindow window;
    private ScheduledFuture<?> watchdog;
    private ScheduledThreadPoolExecutor executor;
    private final Map<Integer, Target> targets = new LinkedHashMap<>();
    private final ArrayDeque<Target> suspended = new ArrayDeque<>();
    private final Paths paths;
    private Target active;
    private int tickNumber;
    private long deadline;
    private int skippedEvents;

    public CallRecorder(long limitNanos) {
        this(limitNanos, -1);
    }

    public CallRecorder(long limitNanos, int maxRepeats) {
        this(limitNanos, maxRepeats, 5_000_000_000L, 128L << 20, 256L << 20);
    }

    public CallRecorder(long limitNanos, int maxRepeats, long hardLimitNanos,
                        long memoryLimitBytes, long heapReserveBytes) {
        this(new Limits(limitNanos, maxRepeats, hardLimitNanos, memoryLimitBytes, heapReserveBytes));
    }

    public CallRecorder(Limits limits) {
        this.limits = limits;
        session = new AgentSession(true, false, limits.memoryBytes);
        this.paths = new Paths();
    }

    public static boolean isInstalled() { return !AgentSession.jvmShuttingDown() && AgentSession.supported(); }
    public static int apiVersion() { return 26; }
    public static void beginJvmShutdown() { AgentSession.beginJvmShutdown(); }

    public void use(PreparedAgent agent) {
        if (executor != null) throw new IllegalStateException("Calls capture already started");
        AgentSession prepared = agent.session();
        if (!prepared.instrumentCalls) throw new IllegalArgumentException("Calls were not prepared");
        session = prepared;
        this.prepared = true;
    }

    /** Kept for existing callers. Refresh a retained preparation before activating the recorder. */
    @Deprecated
    public void use(PreparedAgent agent, boolean allowNewHooks) { use(agent); }

    public void start() {
        install(null, null);
        activate();
    }

    public void install(Class<?> anchor, AgentWork work) { AgentSession.install(session, anchor, work); }
    public void cancelInstall() { session.cancelInstall(); }

    public void activate() {
        synchronized (LIFECYCLE) {
            session.recordingWindow(true, !prepared, prepared);
            recording = this;
            CaptureGate.activate(true);
            executor = new ScheduledThreadPoolExecutor(1, task -> {
                var thread = new Thread(task, "TickSight call watchdog");
                thread.setDaemon(true);
                return thread;
            });
            executor.setRemoveOnCancelPolicy(true);
            watchdog = executor.scheduleAtFixedRate(this::watch, 10, 10, TimeUnit.MILLISECONDS);
        }
    }

    public void stop() {
        freeze();
        restore();
    }

    public void freeze() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Only the recording owner can finalize its data");
        session.recordingWindow(false);
        synchronized (LIFECYCLE) {
            if (watchdog != null) watchdog.cancel(false);
            if (executor != null) executor.shutdown();
            if (recording == this) {
                recording = null;
                CaptureGate.deactivate();
            }
        }
        // Only the owner closes frames or mutates collected data. The watchdog never does.
        if (stopped.get() == null) closeActivePaths(System.nanoTime());
        else finishStoppedPaths();
        window = null;
    }

    public void restore() { AgentSession.restore(session); }

    public Runnable restoration() { return session.restoration(); }

    public void beginServerTick() {
        beginServerTick(tickNumber + 1);
    }

    public void beginServerTick(int number) {
        beginServerTick(number, limits);
    }

    public void beginServerTick(Limits next) {
        beginServerTick(tickNumber + 1, next);
    }

    private void beginServerTick(int number, Limits next) {
        tickNumber = number;
        if (stopped.get() != null) return;
        synchronized (LIFECYCLE) {
            if (stopped.get() == null) {
                long now = System.nanoTime();
                limits = next;
                // The soft limit is exclusive, the hard limit inclusive.
                long softDeadline = next.tickNanos == Long.MAX_VALUE ? Long.MAX_VALUE : next.tickNanos + 1;
                deadline = now + Math.min(next.hardTickNanos, softDeadline);
                window = new TickWindow(number, now, next);
                if (reservedBytes > next.memoryBytes) abort("memory", window, now, next.memoryBytes);
                else if (heapAvailable() < next.heapReserveBytes) abort("heap", window, now, next.heapReserveBytes);
            }
        }
    }

    public long endServerTick() {
        TickWindow current = window;
        long now = System.nanoTime();
        if (current != null) expired(now);
        finishStoppedPaths();
        synchronized (LIFECYCLE) { if (window == current) window = null; }
        return stopped.get() == null ? 0 : current == null ? stopped.get().elapsedNanos() : now - current.started();
    }

    public boolean beginTarget(int id, int tick) {
        if (window == null || stopped.get() != null) return false;
        long now = System.nanoTime();
        if (expired(now)) return false;
        Target target = targets.get(id);
        if (target == null) {
            // Includes the profiler's object metadata and later export maps/lists.
            if (!reserve(4096, 4096)) return false;
            int root = paths.create(0, null);
            if (root == 0) return false;
            target = new Target(root);
            targets.put(id, target);
        }
        // Reentering the same object's tick retains the existing invocation stack.
        if (target.active) return false;
        if (target.tick == null || target.tick.number != tick) {
            if (!reserve(1024, 1024)) return false;
            target.tick = new TickData(tick);
            target.ticks.add(target.tick);
        }
        int slot = touch(target, target.root);
        if (slot < 0) return false;
        if (active != null) suspended.push(active);
        target.active = true;
        target.cursor = target.root;
        target.omittingChildren = false;
        target.tick.counts[slot]++;
        paths.startedAt[target.root] = now;
        active = target;
        return true;
    }

    public void endTarget() {
        Target target = active;
        if (target == null) return;
        long now = System.nanoTime();
        if (expired(now)) return;
        closePath(target, now);
        active = suspended.pollFirst();
    }

    public boolean hasExceededLimit() { return stopped.get() != null; }
    public Stop stopInformation() { return stopped.get(); }
    public long reservedBytes() { return reservedBytes; }
    public AgentSession.LateClasses lateClasses() { return session.lateClasses(); }

    private static long heapAvailable() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
    }

    private void watch() {
        if (AgentSession.jvmShuttingDown()) {
            executor.shutdown();
            return;
        }
        if (stopped.get() != null) {
            try {
                if (!prepared) AgentSession.restore(session);
            } catch (RuntimeException | LinkageError error) {
                System.err.println("[TickSight] " + error);
            } finally {
                executor.shutdown();
            }
            return;
        }
        TickWindow current = window;
        if (current == null) return;
        long now = System.nanoTime();
        if (now - current.started() >= current.limits.hardTickNanos) {
            abort("hard_tick_time", current, now, current.limits.hardTickNanos);
        } else if (heapAvailable() < current.limits.heapReserveBytes) {
            abort("heap", current, now, current.limits.heapReserveBytes);
        }
    }

    private void abort(String reason, TickWindow current, long now, long limit) {
        synchronized (LIFECYCLE) {
            if (current != window || stopped.get() != null) return;
            var stop = new Stop(reason, current == null ? tickNumber : current.number(),
                    current == null ? 0 : Math.max(0, now - current.started()), limit,
                    reservedBytes, limits.memoryBytes, heapAvailable(), limits.heapReserveBytes);
            if (stopped.compareAndSet(null, stop)) {
                if (recording == this) {
                    recording = null;
                    CaptureGate.deactivate();
                }
                session.recordingWindow(false);
            }
        }
    }

    /** Checks before allocation; charges array growth AND reserved export storage. */
    private boolean reserve(long bytes) {
        return reserve(bytes, 0);
    }

    private boolean reserve(long bytes, long exportBytes) {
        return reserve(bytes, exportBytes, true);
    }

    private boolean reserve(long bytes, long exportBytes, boolean allocating) {
        if (stopped.get() != null) return false;
        if (exportBytes > (128L << 20) - exportReservedBytes) {
            abort("report_size", window, System.nanoTime(), 128L << 20);
            return false;
        }
        if (bytes < 0 || bytes > limits.memoryBytes - reservedBytes) {
            abort("memory", window, System.nanoTime(), limits.memoryBytes);
            return false;
        }
        if (allocating && bytes > heapAvailable() - limits.heapReserveBytes) {
            abort("heap", window, System.nanoTime(), limits.heapReserveBytes);
            return false;
        }
        reservedBytes += bytes;
        exportReservedBytes += exportBytes;
        return true;
    }

    private record MethodEntry(long owner, int hash, int id, String className, String name, String descriptor) {
        boolean matches(long methodOwner, String methodName, String methodDescriptor) {
            return owner == methodOwner && name.equals(methodName) && descriptor.equals(methodDescriptor);
        }
    }

    /** Owner-thread only. The emitted owner number distinguishes loaders without retaining any Class. */
    private final class RecordedMethods {
        private final ArrayList<MethodEntry> entries = new ArrayList<>();
        private MethodEntry[] table = new MethodEntry[8];

        MethodEntry get(long owner, String className, String name, String descriptor) {
            int hash = 31 * (31 * Long.hashCode(owner) + name.hashCode()) + descriptor.hashCode();
            hash ^= hash >>> 16;
            int slot = hash & (table.length - 1);
            for (MethodEntry entry; (entry = table[slot]) != null; slot = (slot + 1) & (table.length - 1)) {
                if (entry.matches(owner, name, descriptor))
                    return entry;
            }
            long characters = (long) className.length() + name.length() + descriptor.length();
            long exportBytes = 256 + 12 * characters;
            if (!reserve(128 + exportBytes, exportBytes)) return null;
            if (entries.size() >= table.length / 2) {
                int length = table.length * 2;
                if (!reserve(64 + 8L * length)) return null;
                MethodEntry[] larger = new MethodEntry[length];
                for (MethodEntry entry : table) {
                    if (entry != null) larger[emptySlot(larger, entry.hash)] = entry;
                }
                table = larger;
                slot = emptySlot(table, hash);
            }
            MethodEntry entry = new MethodEntry(owner, hash, entries.size(), className, name, descriptor);
            entries.add(entry);
            table[slot] = entry;
            return entry;
        }

        private int emptySlot(MethodEntry[] index, int hash) {
            int slot = hash & (index.length - 1);
            while (index[slot] != null) slot = (slot + 1) & (index.length - 1);
            return slot;
        }
    }

    private boolean expired(long now) {
        if (stopped.get() == null) {
            if (now - deadline < 0) return false;
            TickWindow current = window;
            if (current == null) return false;
            if (now - current.started() >= limits.hardTickNanos) abort("hard_tick_time", current, now, limits.hardTickNanos);
            else if (now - current.started() > limits.tickNanos) abort("tick_time", current, now, limits.tickNanos);
        }
        if (stopped.get() == null) return false;
        finishStoppedPaths();
        return true;
    }

    private void finishStoppedPaths() {
        Stop stop = stopped.get();
        TickWindow current = window;
        if (stop == null || current == null) return;
        long duration = stop.reason().equals("tick_time") || stop.reason().equals("hard_tick_time")
                ? stop.limit() : stop.elapsedNanos();
        closeActivePaths(current.started() + duration);
    }

    private void closeActivePaths(long end) {
        if (active != null) closePath(active, end);
        for (Target target : suspended) closePath(target, end);
        active = null;
        suspended.clear();
    }

    private void closePath(Target target, long end) {
        int node = target.cursor;
        if (target.omittingChildren) {
            target.tick.untracedTimes[paths.slots[node]] += Math.max(0, end - paths.startedAt[node]);
        }
        for (; node != 0; node = paths.parents[node]) {
            target.tick.times[paths.slots[node]] += Math.max(0, end - paths.startedAt[node]);
        }
        target.active = false;
        target.cursor = 0;
        target.omittingChildren = false;
    }

    private int touch(Target target, int node) {
        if (paths.ticks[node] != target.tick) {
            int parent = paths.parents[node];
            int slot = target.tick.add(node, parent == 0 ? -1 : paths.slots[parent]);
            if (slot < 0) return -1;
            paths.ticks[node] = target.tick;
            paths.slots[node] = slot;
        }
        return paths.slots[node];
    }

    public static long enter(long generation, long methodOwner, String className, String name, String descriptor) {
        CallRecorder recorder = recording;
        if (recorder == null || recorder.owner != Thread.currentThread()) return 0;
        Target target = recorder.active;
        if (target == null || recorder.session.generation != generation) return 0;
        try {
            return recorder.enterMethod(target, methodOwner, className, name, descriptor);
        } catch (RuntimeException | LinkageError error) {
            recorder.captureFailed(error);
            return 0;
        }
    }

    private long enterMethod(Target target, long methodOwner, String className, String name, String descriptor) {
        if (target.omittingChildren) {
            // No frame is opened. Its matching normal or exceptional exit has a zero token.
            if ((++skippedEvents & 31) == 0) expired(System.nanoTime());
            return 0;
        }
        long now = System.nanoTime();
        if (expired(now)) return 0;
        int node = paths.child(target.cursor, methodOwner, className, name, descriptor);
        if (node == 0) { finishStoppedPaths(); return 0; }
        int slot = touch(target, node);
        if (slot < 0) { finishStoppedPaths(); return 0; }
        long count = ++target.tick.counts[slot];
        paths.startedAt[node] = now;
        target.cursor = node;
        if (limits.maxRepeats >= 0 && count > limits.maxRepeats) {
            if (!target.tick.omit(slot)) { finishStoppedPaths(); return 0; }
            target.omittingChildren = true;
        }
        return capture;
    }

    public static void exit(long generation, long capture) {
        if (capture == 0) return;
        CallRecorder recorder = recording;
        if (recorder == null || capture != recorder.capture || recorder.session.generation != generation
                || recorder.owner != Thread.currentThread()) return;
        try {
            recorder.exitMethod();
        } catch (RuntimeException | LinkageError error) {
            recorder.captureFailed(error);
        }
    }

    private void exitMethod() {
        Target target = active;
        if (target == null) return;
        int node = target.cursor;
        if (node == target.root) return;
        long now = System.nanoTime();
        if (expired(now)) return;
        int slot = paths.slots[node];
        long elapsed = now - paths.startedAt[node];
        target.tick.times[slot] += elapsed;
        if (target.omittingChildren) {
            target.tick.untracedTimes[slot] += elapsed;
            target.omittingChildren = false;
        }
        target.cursor = paths.parents[node];
    }

    private void captureFailed(Throwable error) {
        abort("capture_error", window, System.nanoTime(), 0);
        System.err.println("[TickSight] Call capture failed: " + error);
    }

    public Result result() {
        synchronized (LIFECYCLE) {
            if (recording == this) throw new IllegalStateException("Stop the recording before exporting its data");
        }
        // Read-only views after owner stop: never materialize a second full call tree.
        var usedMethods = new ArrayList<Method>(methods.entries.size());
        for (MethodEntry method : methods.entries)
            usedMethods.add(new Method(method.className, method.name, method.descriptor));
        var result = new LinkedHashMap<Integer, List<Tick>>();
        for (var target : targets.entrySet()) {
            var ticks = new ArrayList<Tick>(target.getValue().ticks.size());
            for (TickData tick : target.getValue().ticks) {
                var calls = new AbstractList<Call>() {
                    @Override public int size() { return tick.size; }
                    @Override public Call get(int slot) {
                        if (slot < 0 || slot >= tick.size) throw new IndexOutOfBoundsException(slot);
                        MethodEntry method = paths.methods[tick.nodes[slot]];
                        return new Call(tick.parents[slot], method == null ? -1 : method.id,
                                tick.counts[slot], tick.times[slot],
                                tick.untracedCounts == null ? 0 : tick.untracedCounts[slot],
                                tick.untracedTimes == null ? 0 : tick.untracedTimes[slot]);
                    }
                };
                ticks.add(new Tick(tick.number, calls));
            }
            result.put(target.getKey(), ticks);
        }
        return new Result(usedMethods, result, session.transformer().skippedClasses(), session.skippedMethods());
    }

    private static final class Target {
        final int root;
        final List<TickData> ticks = new ArrayList<>();
        TickData tick;
        int cursor;
        boolean omittingChildren;
        boolean active;

        Target(int root) { this.root = root; }
    }

    private final class TickData {
        final int number;
        int size;
        int[] nodes = new int[16];
        int[] parents = new int[16];
        long[] counts = new long[16];
        long[] times = new long[16];
        long[] untracedCounts;
        long[] untracedTimes;

        TickData(int number) { this.number = number; }

        int add(int node, int parent) {
            // Agent DTO + Kotlin DTO + list/map storage during bounded, streamed export.
            if (!reserve(256, 256, false)) return -1;
            if (size == nodes.length) {
                int length = size * 2;
                if (!reserve(256L + (untracedCounts == null ? 24L : 40L) * length)) return -1;
                nodes = Arrays.copyOf(nodes, length);
                parents = Arrays.copyOf(parents, length);
                counts = Arrays.copyOf(counts, length);
                times = Arrays.copyOf(times, length);
                if (untracedCounts != null) {
                    untracedCounts = Arrays.copyOf(untracedCounts, length);
                    untracedTimes = Arrays.copyOf(untracedTimes, length);
                }
            }
            nodes[size] = node;
            parents[size] = parent;
            return size++;
        }

        boolean omit(int slot) {
            if (untracedCounts == null) {
                if (!reserve(128L + 16L * nodes.length)) return false;
                untracedCounts = new long[nodes.length];
                untracedTimes = new long[nodes.length];
            }
            untracedCounts[slot]++;
            return true;
        }
    }

    /** Interns paths once per profile, independently of per-tick measurements. */
    private final class Paths {
        int size = 1; // Zero is the empty cursor and hash-table sentinel.
        int[] parents = new int[2];
        MethodEntry[] methods = new MethodEntry[2];
        int[] lastChildren = new int[2];
        TickData[] ticks = new TickData[2];
        int[] slots = new int[2];
        long[] startedAt = new long[2];
        long[] keys = new long[4];
        int[] children = new int[4];
        // Alternating sibling calls miss lastChildren; each entry is validated against its full edge.
        final int[] recentMethods = new int[128];
        int edges;

        Paths() { reserve(1024); }

        int create(int parent, MethodEntry method) {
            if (size == parents.length) {
                int length = size * 2;
                if (!reserve(384L + 40L * length)) return 0;
                parents = Arrays.copyOf(parents, length);
                methods = Arrays.copyOf(methods, length);
                lastChildren = Arrays.copyOf(lastChildren, length);
                ticks = Arrays.copyOf(ticks, length);
                slots = Arrays.copyOf(slots, length);
                startedAt = Arrays.copyOf(startedAt, length);
            }
            parents[size] = parent;
            methods[size] = method;
            return size++;
        }

        int child(int parent, long owner, String className, String name, String descriptor) {
            int last = lastChildren[parent];
            // Repeated edges hit the already-recorded path without hashing the signature again.
            if (last != 0 && methods[last].matches(owner, name, descriptor)) return last;
            MethodEntry method = CallRecorder.this.methods.get(owner, className, name, descriptor);
            if (method == null) return 0;
            int bucket = method.id & (recentMethods.length - 1);
            int cached = recentMethods[bucket];
            if (parents[cached] == parent && methods[cached] == method) return lastChildren[parent] = cached;
            long key = (long) parent << 32 | method.id & 0xffffffffL;
            int position = hash(key) & (keys.length - 1);
            while (children[position] != 0) {
                if (keys[position] == key) {
                    int child = children[position];
                    recentMethods[bucket] = child;
                    return lastChildren[parent] = child;
                }
                position = (position + 1) & (keys.length - 1);
            }
            if ((edges + 1) * 2 >= keys.length) {
                if (!growIndex()) return 0;
                position = hash(key) & (keys.length - 1);
                while (children[position] != 0) position = (position + 1) & (keys.length - 1);
            }
            int child = create(parent, method);
            if (child == 0) return 0;
            keys[position] = key;
            children[position] = child;
            edges++;
            recentMethods[bucket] = child;
            return lastChildren[parent] = child;
        }

        private boolean growIndex() {
            if (keys.length > Integer.MAX_VALUE / 2) {
                abort("memory", window, System.nanoTime(), limits.memoryBytes);
                return false;
            }
            if (!reserve(128L + 24L * keys.length)) return false;
            long[] oldKeys = keys;
            int[] oldChildren = children;
            keys = new long[keys.length * 2];
            children = new int[keys.length];
            for (int index = 0; index < oldKeys.length; index++) {
                if (oldChildren[index] == 0) continue;
                int position = hash(oldKeys[index]) & (keys.length - 1);
                while (children[position] != 0) position = (position + 1) & (keys.length - 1);
                keys[position] = oldKeys[index];
                children[position] = oldChildren[index];
            }
            return true;
        }

        private static int hash(long key) {
            key ^= key >>> 33;
            key *= 0xff51afd7ed558ccdL;
            key ^= key >>> 33;
            key *= 0xc4ceb9fe1a85ec53L;
            key ^= key >>> 33;
            return (int) key;
        }
    }
}
