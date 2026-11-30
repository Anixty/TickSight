package net.anixty.ticksight.agent;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Partitions server-thread wall time into exclusive intervals. */
public final class LocationRecorder {
    public static final int SERVER_TICK = 1, WORLD = 2, ENTITY = 3, BLOCK_ENTITY = 4,
            BLOCK = 5, FLUID = 6, NEIGHBOR = 7, BLOCK_EVENT = 8, CHUNK = 9, RANDOM = 10,
            TASK = 11, WRAP_TASK = 12, CAPABILITY = 13, CACHED_CAPABILITY = 14,
            RECEIVER = 15, RANDOM_FLUID = 16, ADMIT_TASK = 17, CAPABILITY_OWNER = 18, OPTIONAL_HANDLER = 19,
            WORLD_EVENT = 20, NEIGHBOR_STATE = 21, LEVEL_PRE = 22, LEVEL_POST = 23,
            SERVER_PRE = 24, SERVER_POST = 25, HANDLER_BODY = 26, DISPATCH = 27,
            LEVEL_BLOCK_OPERATION = 28, CHUNK_BLOCK_OPERATION = 29, CHUNK_OPERATION = 30,
            LEVEL_BLOCK_ENTITY = 31, BLOCK_INTERACTION = 32, ENTITY_OPERATION = 33, ENDPOINT_ARGUMENT = 34,
            LEVEL_SECTION_OPERATION = 35, EXPLICIT_BLOCK_TARGET = 36, EXPLICIT_WORLD = 37,
            REFLECTED_LISTENER = 38, PROXY_LISTENER = 39;

    public record LookupDetail(String api, String side, String block, String blockEntity, String entity) {
        LookupDetail merge(LookupDetail next) {
            if (next == null || !Objects.equals(api, next.api) || !Objects.equals(side, next.side)
                    || conflictsWith(next)) return null;
            if (next.block == null && next.blockEntity == null && next.entity == null) return this;
            return new LookupDetail(api, side, block == null ? next.block : block,
                    blockEntity == null ? next.blockEntity : blockEntity, entity == null ? next.entity : entity);
        }

        private boolean conflictsWith(LookupDetail next) {
            return next != null && (different(api, next.api)
                    || (api != null && api.equals(next.api) && !Objects.equals(side, next.side))
                    || different(block, next.block) || different(blockEntity, next.blockEntity) || different(entity, next.entity));
        }

        private static boolean different(String first, String next) {
            return first != null && next != null && !first.equals(next);
        }
    }

    public record Point(String dimension, Integer x, Integer y, Integer z, String kind,
                        String label, Integer entityId, String entityUuid, boolean included, LookupDetail lookup) {
        public Point(String dimension, Integer x, Integer y, Integer z, String kind,
                     String label, Integer entityId, String entityUuid, boolean included) {
            this(dimension, x, y, z, kind, label, entityId, entityUuid, included, null);
        }

        boolean exact() { return x != null && y != null; }

        Point withLookup(LookupDetail detail) {
            return new Point(dimension, x, y, z, kind, label, entityId, entityUuid, included, detail);
        }
    }

    public record Limits(long hardTickNanos, long memoryBytes, long heapReserveBytes) {}

    public interface Bridge {
        Point locate(int kind, Object receiver, Object first, Object second, Object world);
        default Point locateLookup(int kind, Object receiver, Object first, Object second, Object state,
                                   Object blockEntity, Object context, Object world) {
            return kind == CAPABILITY_OWNER ? receiver(receiver) : locate(kind, receiver, first, second, world);
        }
        Point receiver(Object receiver);
        default boolean mayBeReceiver(Object receiver) { return true; }
        default boolean sameReceiverPoint(Object receiver, Point point) { return false; }
        boolean isServer(Object receiver);
        default Limits windowLimits(Limits previous) { return previous; }
        void tickStarted(int number, long millis, long nanos);
        void tickEnded();
    }

    public record Handler(String name, boolean resolved, List<String> sample, String dispatchRoot) {
        public Handler(String name, boolean resolved, List<String> sample) { this(name, resolved, sample, null); }
    }
    public record Work(Point point, String granularity, long nanos, int calls,
                       String phase, Handler handler, String operation, long tickerNanos, Point previousPoint, Point callerPoint) {}
    public record Origin(Point point, int tasks) {}
    public record Window(int tick, boolean betweenTicks, boolean partial, long elapsedNanos,
                         List<Work> work, List<Origin> origins) {}
    public record MemoryCutoff(long reservedBytes, long requestedBytes, long limitBytes) {}
    public record Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks,
                         List<String> phases, int handlerOverflow, int uninstrumentedReceiverTypes, MemoryCutoff memoryCutoff) {
        public Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks,
                      List<String> phases, int handlerOverflow, int uninstrumentedReceiverTypes) {
            this(windows, cutoff, skippedClasses, hooks, phases, handlerOverflow, uninstrumentedReceiverTypes, null);
        }
    }

    static final class Binding {
        private Point point;
        private Binding parent;
        private int rank;

        Binding(Point point) { this.point = point; }

        private Binding root() {
            Binding node = this;
            while (node.parent != null) {
                if (node.parent.parent != null) node.parent = node.parent.parent;
                node = node.parent;
            }
            return node;
        }

        Point point() { return root().point; }

        void observe(Point other) {
            Binding root = root();
            root.point = commonPoint(root.point, other);
        }

        // A Forge LazyOptional and the actual value returned by its getValue represent
        // the same observed endpoint. Existing work keys must see later ambiguity too.
        void link(Binding other) {
            Binding first = root(), second = other.root();
            if (first == second) return;
            if (first.rank < second.rank) {
                second.link(first);
                return;
            }
            first.point = commonPoint(first.point, second.point);
            second.point = null;
            second.parent = first;
            if (first.rank == second.rank) first.rank++;
        }

        private static Point commonPoint(Point a, Point b) {
            if (a == null || b == null || a.included() != b.included()
                    || !Objects.equals(a.dimension(), b.dimension())) return null;
            if (a.equals(b)) return a;
            if (!Objects.equals(a.x(), b.x()) || !Objects.equals(a.y(), b.y()) || !Objects.equals(a.z(), b.z()))
                return new Point(a.dimension(), null, null, null, "world", "Shared handler", null, null, a.included());
            if (Objects.equals(a.entityId(), b.entityId()) && Objects.equals(a.entityUuid(), b.entityUuid())
                    && Objects.equals(a.kind(), b.kind()) && Objects.equals(a.label(), b.label()) && a.lookup() != null) {
                LookupDetail detail = a.lookup().merge(b.lookup());
                if (detail != null) return a.withLookup(detail);
            }
            return new Point(a.dimension(), a.x(), a.y(), a.z(), "capability", "Shared handler", null, null, a.included());
        }
    }

    private record SavedSlice(Point point, Point previous, String phase, Handler handler, String operation, Point caller) {}

    /** One canonical key across windows. Bindings and listener names can change until capture ends. */
    private static final class WorkKey {
        Object source;
        int windowId = -1;
        Measurement latest;

        WorkKey(Object source) { this.source = source; }

        void resolve(IdentityHashMap<PhaseTrace.Name, Handler> handlers) {
            if (source instanceof PhaseTrace.Slice slice) {
                PhaseTrace.Context context = slice.context();
                Handler handler = context == null || context.handler() == null ? null : handlers.computeIfAbsent(context.handler(),
                        name -> new Handler(name.label(), name.method != null, name.sample,
                                name.dispatchRoot == null ? null : name.dispatchRoot.label()));
                Point target = point(slice.place());
                Point caller = target == null || target.included() && target.x() == null ? slice.caller() : null;
                source = new SavedSlice(target, point(slice.previousPlace()), context == null ? null : context.phase(),
                        handler, context == null ? null : context.operation(), caller);
            } else {
                source = point(source);
            }
            latest = null;
        }
    }

    private static final class Measurement {
        final WorkKey key;
        long nanos;
        long tickerNanos;
        int calls;

        Measurement(WorkKey key) { this.key = key; }
    }

    /** Completed windows share immutable metadata and materialize only the Work requested by the consumer. */
    private static final class WorkRows extends AbstractList<Work> implements RandomAccess {
        final ArrayList<Measurement> rows = new ArrayList<>();

        @Override public int size() { return rows.size(); }

        @Override public Work get(int index) {
            Measurement row = rows.get(index);
            Object source = row.key == null ? null : row.key.source;
            if (source instanceof SavedSlice slice) {
                return new Work(slice.point, granularity(slice.point), row.nanos, row.calls,
                        slice.phase, slice.handler, slice.operation, row.tickerNanos, slice.previous, slice.caller);
            }
            Point point = (Point) source;
            return new Work(point, granularity(point), row.nanos, row.calls, null, null, null, row.tickerNanos, point, null);
        }
    }

    private static final class MutableWindow {
        final int id;
        final int tick;
        final boolean betweenTicks;
        final long start;
        long last;
        long elapsed;
        long excludedAgentNanos;
        long promotionStarted;
        boolean partial;
        final Measurement unattributed = new Measurement(null);
        final WorkRows work = new WorkRows();
        Map<Object, Integer> origins = new LinkedHashMap<>();
        List<Origin> savedOrigins;

        MutableWindow(int id, int tick, boolean betweenTicks, long start) {
            this.id = id;
            this.tick = tick;
            this.betweenTicks = betweenTicks;
            this.start = start;
            last = start;
            work.rows.add(unattributed);
        }

        List<Origin> resolveOrigins() {
            if (savedOrigins == null) {
                var result = new ArrayList<Origin>(origins.size());
                for (var entry : origins.entrySet()) {
                    Point point = point(entry.getKey());
                    if (point != null && point.exact() && point.included()) result.add(new Origin(point, entry.getValue()));
                }
                savedOrigins = List.copyOf(result);
                origins = null;
            }
            return savedOrigins;
        }
    }

    private record Frame(long token, Object place, int kind, Object world, PhaseTrace.Context phase,
                         Object key, Measurement measurement, long started, Object previousPlace, boolean ordinaryTicker, Point activeOwner) {}
    private record TaskOrigin(Object place, Point caller) {}
    private static final AtomicLong CAPTURES = new AtomicLong();
    private static volatile LocationRecorder recording;
    private AgentSession session;
    private boolean prepared;
    private final Thread owner = Thread.currentThread();
    private final Bridge bridge;
    private Limits limits;
    private final ArrayDeque<Frame> scopes = new ArrayDeque<>();
    private final ArrayList<MutableWindow> finished = new ArrayList<>();
    private Map<Object, WorkKey> workKeys = new HashMap<>();
    private final java.util.Set<Class<?>> promotedReceivers = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final IdentityHashMap<Object, Binding> handlers = new IdentityHashMap<>();
    private final IdentityHashMap<Object, TaskOrigin> tasks = new IdentityHashMap<>();
    private final PhaseTrace phaseTrace = new PhaseTrace();
    private final ArrayDeque<DispatchGate.RelayTarget> proxyCallbacks = new ArrayDeque<>();
    private ScheduledExecutorService watchdog;
    private MutableWindow window;
    private final long capture = CAPTURES.incrementAndGet();
    private long nextToken = capture << 32;
    private long estimatedBytes;
    private MemoryCutoff memoryCutoff;
    private long workSamples;
    private int distinctWorkKeys;
    private int taskCapacityCharged;
    private int tick;
    private int uninstrumentedReceiverTypes;
    private boolean resolving;
    private volatile String cutoff;

    public LocationRecorder(Bridge bridge, long hardLimit, long memoryLimit, long heapReserve) {
        this.bridge = bridge;
        this.limits = new Limits(hardLimit, memoryLimit, heapReserve);
        session = new AgentSession(false, true, memoryLimit);
    }

    public void start() {
        install(null, null);
        activate();
    }

    public void install(Class<?> anchor, AgentWork work) {
        AgentSession.install(session, anchor, work);
    }

    public void use(PreparedAgent agent) {
        if (watchdog != null) throw new IllegalStateException("Locations capture already started");
        AgentSession prepared = agent.session();
        if (!prepared.instrumentLocations) throw new IllegalArgumentException("Locations were not prepared");
        session = prepared;
        this.prepared = true;
    }

    /** Kept for existing callers. Refresh a retained preparation before activating the recorder. */
    @Deprecated
    public void use(PreparedAgent agent, boolean allowNewHooks) { use(agent); }

    public void cancelInstall() { session.cancelInstall(); }

    public void activate() {
        session.recordingWindow(true, false, prepared);
        recording = this;
        CaptureGate.activate(false);
        watchdog = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "TickSight location watchdog");
            thread.setDaemon(true);
            return thread;
        });
        watchdog.scheduleAtFixedRate(this::watch, 10, 10, TimeUnit.MILLISECONDS);
    }

    private void watch() {
        if (AgentSession.jvmShuttingDown()) {
            watchdog.shutdown();
            return;
        }
        Frame sampled = null;
        synchronized (this) {
            if (window != null && cutoff == null) {
                long now = System.nanoTime();
                if (now - window.start >= limits.hardTickNanos) freeze("hard_tick_time", window.start + limits.hardTickNanos);
                else if (heapAvailable() < limits.heapReserveBytes) freeze("heap", now);
                else {
                    Frame frame = scopes.peek();
                    if (frame != null && frame.phase() != null && frame.phase().handler() != null) {
                        Point point = point(frame.place());
                        if (phaseTrace.reserveSample(frame.phase().handler(), now - frame.started(), point != null && point.exact()))
                            sampled = frame;
                    }
                }
            }
        }
        if (sampled != null) {
            // Taking a JVM stack snapshot can block. Never hold the recorder
            // monitor while the server thread can be entering or leaving a scope.
            try {
                var stack = owner.getStackTrace();
                synchronized (this) {
                    if (recording == this && scopes.peek() == sampled) phaseTrace.sample(sampled.phase().handler(), stack);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Optional diagnostics must not interrupt the hard-limit watchdog.
            }
        }
        if (cutoff == null) return;
        try {
            if (!prepared) AgentSession.restore(session);
        } catch (RuntimeException | LinkageError error) {
            System.err.println("[TickSight] " + error);
        } finally {
            watchdog.shutdown();
        }
    }

    private static long heapAvailable() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
    }

    public void stop() {
        freeze();
        restore();
    }

    public void freeze() {
        synchronized (this) {
            if (watchdog != null) watchdog.shutdown();
            freeze(null, System.nanoTime());
        }
    }

    public void restore() { AgentSession.restore(session); }

    public Runnable restoration() { return session.restoration(); }

    private void freeze(String reason, long now) {
        if (recording == this) {
            recording = null;
            CaptureGate.deactivate();
            if (estimatedBytes >= (1L << 20) || "memory".equals(reason)) {
                System.err.println("[TickSight] Location recorder retained work_keys=" + distinctWorkKeys
                        + " work_samples=" + workSamples + " estimated_bytes=" + estimatedBytes);
            }
        }
        session.recordingWindow(false);
        if (cutoff == null) cutoff = reason;
        if (window != null) endWindow(now, true);
        scopes.clear();
        proxyCallbacks.clear();
        tasks.clear();
        handlers.clear();
        promotedReceivers.clear();
        phaseTrace.clear();
    }

    public String cutoff() { return cutoff; }
    public AgentSession.LateClasses lateClasses() { return session.lateClasses(); }

    private boolean reserve(long bytes, long now) {
        if (bytes > limits.memoryBytes - estimatedBytes) {
            if (cutoff == null) memoryCutoff = new MemoryCutoff(estimatedBytes, bytes, limits.memoryBytes);
            freeze("memory", now);
            return false;
        }
        estimatedBytes += bytes;
        return true;
    }

    public synchronized Report result() {
        if (recording == this) throw new IllegalStateException("Stop before exporting locations");
        if (!workKeys.isEmpty()) {
            var names = new IdentityHashMap<PhaseTrace.Name, Handler>();
            for (WorkKey key : workKeys.values()) key.resolve(names);
            workKeys = new HashMap<>();
        }
        var result = new ArrayList<Window>(finished.size());
        for (MutableWindow sample : finished) {
            result.add(new Window(sample.tick, sample.betweenTicks, sample.partial, sample.elapsed,
                    sample.work, sample.resolveOrigins()));
        }
        var phases = new ArrayList<String>();
        for (int kind : new int[]{TASK, LEVEL_PRE, LEVEL_POST, SERVER_PRE, SERVER_POST}) {
            if (session.transformer().hasHook(kind)) phases.add(PhaseTrace.phase(kind));
        }
        return new Report(List.copyOf(result), cutoff, session.transformer().skippedClasses(),
                session.transformer().hooks(), List.copyOf(phases), phaseTrace.overflow(), uninstrumentedReceiverTypes, memoryCutoff);
    }

    private static Point point(Object place) {
        return place instanceof Binding binding ? binding.point() : (Point) place;
    }

    private static String granularity(Point point) {
        if (point == null) return "unknown";
        if (!point.included()) return "outside";
        if (point.exact()) return "exact";
        return point.x() != null ? "chunk" : "world";
    }

    public static long enter(long generation, int kind, Object receiver, Object first, Object second) {
        return enterOperation(generation, kind, receiver, first, second, null);
    }

    public static long enterOperation(long generation, int kind, Object receiver, Object first, Object second, String operation) {
        LocationRecorder r = recording;
        if (r == null || r.session.generation != generation || r.owner != Thread.currentThread() || r.resolving) return 0;
        if ((kind == ENTITY || kind == BLOCK_ENTITY || kind == LEVEL_BLOCK_ENTITY)
                && first != null && !r.ensureReceiver(first)) return 0;
        long token;
        long nanos;
        synchronized (r) {
            if (recording != r) return 0;
            if ((kind == RECEIVER || kind == HANDLER_BODY) && r.window == null) return 0;
            r.resolving = true;
            try {
                Frame parent = r.scopes.peek();
                boolean resolve = parent != null && r.phaseTrace.canResolve(parent.phase());
                if (kind == HANDLER_BODY) {
                    if (receiver != null && r.handlers.containsKey(receiver)) kind = RECEIVER;
                    else if (!resolve) return 0;
                }
                if (kind == RECEIVER && !resolve && !r.bridge.mayBeReceiver(receiver) && !r.handlers.containsKey(receiver)) return 0;
                if (kind == RECEIVER && !resolve && parent != null && parent.place() instanceof Point point && point.equals(parent.activeOwner())
                        && (parent.phase() == null || parent.phase().phase().equals("SERVER_TICK"))
                        && r.bridge.sameReceiverPoint(receiver, point)) return 0;
                nanos = System.nanoTime();
                if (r.expired(nanos)) return 0;
                token = r.open(kind, receiver, first, second, operation, nanos);
            } catch (Exception | LinkageError error) {
                r.fail(error, System.nanoTime());
                return 0;
            } finally {
                r.resolving = false;
            }
        }
        if (token != 0 && kind == SERVER_TICK) {
            try {
                r.bridge.tickStarted(r.tick, System.currentTimeMillis(), nanos);
            } catch (Exception | LinkageError error) {
                synchronized (r) { r.fail(error, System.nanoTime()); }
            }
        }
        return token;
    }

    long open(int kind, Object receiver, Object first, Object second, String operation, long nanos) {
        if (kind == SERVER_TICK) {
            if (!bridge.isServer(receiver) || window != null) return 0;
            if (!beginWindow(false, nanos)) return 0;
            return push(null, kind, nanos);
        }
        if (kind == TASK) {
            if (!bridge.isServer(receiver) || scopes.peek() != null && scopes.peek().kind() == TASK) return 0;
            if (window == null && !beginWindow(true, nanos)) return 0;
            TaskOrigin origin = tasks.remove(first);
            Object source = origin == null ? null : origin.place();
            if (source != null) {
                if (!window.origins.containsKey(source) && !reserve(256, nanos)) return 0;
                window.origins.merge(source, 1, Integer::sum);
            }
            Frame parent = scopes.peek();
            PhaseTrace.Context phase = parent == null ? new PhaseTrace.Context("BETWEEN_TASKS", null, null)
                    : parent.phase() == null ? new PhaseTrace.Context("SERVER_TICK", null, null) : parent.phase();
            // Running an item from a queue is a task boundary even if the event loop
            // was pumped synchronously by an unrelated spatial frame.
            Point caller = origin == null ? null : origin.caller();
            return push(null, kind, nanos, parent == null ? null : parent.world(), phase, caller);
        }
        if (window == null) return 0;
        if (kind == REFLECTED_LISTENER) {
            Frame parent = scopes.peek();
            if (parent == null || parent.kind() != PROXY_LISTENER || first == null
                    || !(second instanceof java.lang.reflect.Method method)) return 0;
            var callback = proxyCallbacks.peek();
            if (callback == null || !callback.owner().isInstance(first) || !callback.matches(method)) return 0;
            return openListener(first, callback, parent, nanos);
        }
        if (kind == ADMIT_TASK) {
            if (bridge.isServer(receiver)) admit(first, false, nanos);
            return 0;
        }
        Frame parent = scopes.peek();
        PhaseTrace.Context phase = parent == null ? null : parent.phase();
        if (phase != null) phaseTrace.resolve(phase.handler());
        if (kind == HANDLER_BODY) return 0;
        if (kind == RECEIVER || kind == ENDPOINT_ARGUMENT) {
            Object target = kind == ENDPOINT_ARGUMENT ? first : receiver;
            Point point = bridge.receiver(target);
            Object location = point != null ? point : handlers.get(target);
            if (location == null && kind == RECEIVER && !bridge.mayBeReceiver(target)) return 0;
            // Existing ordinary ticker rows retain their compact format. New typed
            // endpoints are separated even in the middle of the ordinary server tick.
            PhaseTrace.Context detail = kind == RECEIVER && (phase == null || phase.phase().equals("SERVER_TICK"))
                    ? phase : operation(phase, operation);
            if (location != null && Objects.equals(parent.place(), location) && Objects.equals(parent.phase(), detail)
                    && (kind != RECEIVER || Objects.equals(parent.activeOwner(), point))) return 0;
            return push(location, kind, nanos, parent.world(), detail);
        }
        Object world = parent == null ? null : parent.world();
        String boundary = PhaseTrace.phase(kind);
        if (boundary != null) {
            boolean level = kind == LEVEL_PRE || kind == LEVEL_POST;
            Point point = level ? bridge.locate(WORLD_EVENT, receiver, first, second, world) : null;
            return push(point, kind, nanos, level ? first : null, new PhaseTrace.Context(boundary, null, null));
        }
        Point point = bridge.locate(kind, receiver, first, second, world);
        Object nextWorld = kind == WORLD ? receiver : kind == WORLD_EVENT || kind == EXPLICIT_WORLD ? first : world;
        PhaseTrace.Context detail = operation != null ? operation(phase, operation)
                : phase == null || point == null || !point.exact() && point.x() == null ? phase : operation(phase, point.kind());
        return push(point, kind, nanos, nextWorld, detail);
    }

    private static PhaseTrace.Context operation(PhaseTrace.Context phase, String name) {
        return phase == null ? new PhaseTrace.Context("SERVER_TICK", null, name)
                : new PhaseTrace.Context(phase.phase(), phase.handler(), name);
    }

    private long push(Object place, int kind, long nanos) {
        return push(place, kind, nanos, null, null);
    }

    private long push(Object place, int kind, long nanos, Object world, PhaseTrace.Context phase) {
        Frame parent = scopes.peek();
        Point caller = parent == null ? null : parent.activeOwner();
        if (kind == LEVEL_PRE || kind == LEVEL_POST || kind == SERVER_PRE || kind == SERVER_POST
                || kind == WORLD || kind == WORLD_EVENT) caller = null;
        return push(place, kind, nanos, world, phase, caller);
    }

    private long push(Object place, int kind, long nanos, Object world, PhaseTrace.Context phase, Point caller) {
        Frame parent = scopes.peek();
        Object parentKey = parent == null ? null : parent.key();
        if (!flush(parent, nanos)) return 0;
        Object previous = kind >= LEVEL_BLOCK_OPERATION || kind == DISPATCH || kind == SERVER_PRE || kind == SERVER_POST
                ? parent == null ? null : parent.previousPlace() : place;
        Point fixed = place instanceof Point point ? point : null;
        // A binding may lose its precise position after another lookup, even after this window.
        // Distinguish the caller now, while it still belongs to this particular execution.
        Point fallback = caller != null && caller.included()
                && (fixed == null || fixed.x() == null && fixed.included()) ? caller : null;
        Object key = phase == null && fallback == null ? place : new PhaseTrace.Slice(place, previous, phase, fallback);
        Measurement row;
        if (parent != null && Objects.equals(key, parentKey)) {
            row = parent.measurement();
        } else if (key == null) {
            row = window.unattributed;
        } else {
            WorkKey known = workKeys.get(key);
            if (known == null || known.windowId != window.id) {
                // A new key retains its location/context graph. A repeat retains only a
                // Measurement and an ArrayList slot, including room for array growth.
                if (!reserve(known == null ? 768 : 80, nanos)) return 0;
                if (known == null) {
                    known = new WorkKey(key);
                    workKeys.put(key, known);
                    distinctWorkKeys++;
                }
                known.latest = new Measurement(known);
                known.windowId = window.id;
                window.work.rows.add(known.latest);
                workSamples++;
            }
            row = known.latest;
        }
        // Nested calls in the same operation are one observed unit.
        if (parent == null || row != parent.measurement()) row.calls++;
        long token = ++nextToken;
        boolean ordinary = kind == ENTITY || kind == BLOCK_ENTITY || parent != null && parent.ordinaryTicker();
        Point owner = caller;
        if (fixed != null && (!fixed.included() || caller != null && !Objects.equals(caller.dimension(), fixed.dimension()))
                || kind == EXPLICIT_WORLD && fixed == null) owner = null;
        if (spatialOwner(kind, fixed)) owner = fixed;
        scopes.push(new Frame(token, place, kind, world, phase, key, row, nanos, previous, ordinary, owner));
        return token;
    }

    private static boolean spatialOwner(int kind, Point fixed) {
        if (fixed == null || !fixed.exact()) return false;
        return switch (kind) {
            case ENTITY, ENTITY_OPERATION, BLOCK_ENTITY, RECEIVER, RANDOM -> true;
            case BLOCK -> "scheduled_block".equals(fixed.kind());
            default -> false;
        };
    }

    static long relay(long generation, Object delegate, DispatchGate.RelaySite site) {
        LocationRecorder r = recording;
        if (r == null || delegate == null || r.owner != Thread.currentThread() || r.session.generation != generation || r.resolving) return 0;
        synchronized (r) {
            Frame parent = r.scopes.peek();
            if (recording != r || parent == null || parent.phase() == null || parent.phase().handler() == null) return 0;
            long now = System.nanoTime();
            if (r.expired(now)) return 0;
            r.resolving = true;
            try {
                if (!site.registered()) return 0;
                var callback = site.target;
                if (java.lang.reflect.Proxy.isProxyClass(delegate.getClass())) {
                    long token = r.push(parent.place(), PROXY_LISTENER, now, parent.world(), parent.phase());
                    if (token != 0) r.proxyCallbacks.push(callback);
                    return token;
                }
                return r.openListener(delegate, callback, parent, now);
            } catch (RuntimeException | LinkageError error) {
                r.fail(error, now);
                return 0;
            } finally {
                r.resolving = false;
            }
        }
    }

    private long openListener(Object delegate, DispatchGate.RelayTarget callback, Frame parent, long now) {
        if (java.lang.reflect.Proxy.isProxyClass(delegate.getClass())) return 0;
        var handler = phaseTrace.listener(delegate, callback, parent.phase().handler());
        if (handler == null) return 0;
        Point owner = bridge.mayBeReceiver(delegate) ? bridge.receiver(delegate) : null;
        Object place = owner != null ? owner : handlers.get(delegate);
        if (place == null && parent.place() instanceof Point p && p.x() == null) place = p;
        return push(place, DISPATCH, now, parent.world(), new PhaseTrace.Context(parent.phase().phase(), handler, null),
                owner != null ? owner : parent.activeOwner());
    }

    static long dispatch(long generation, Object delegate, Object event, String operation) {
        LocationRecorder r = recording;
        if (r == null || r.session.generation != generation || r.owner != Thread.currentThread() || r.resolving) return 0;
        synchronized (r) {
            Frame parent = r.scopes.peek();
            if (recording != r || parent == null
                    || !PhaseTrace.dispatches(parent.phase(), operation, event, delegate, parent.kind() == TASK)) return 0;
            long now = System.nanoTime();
            if (r.expired(now)) return 0;
            r.resolving = true;
            try {
                var handler = r.phaseTrace.name(delegate, operation);
                if (handler == null) return 0;
                var phase = new PhaseTrace.Context(parent.phase().phase(), handler, null);
                Object target = parent.place() instanceof Point point && point.x() == null ? point : null;
                return r.push(target, DISPATCH, now, parent.world(), phase);
            } catch (RuntimeException | LinkageError error) {
                r.fail(error, now);
                return 0;
            } finally {
                r.resolving = false;
            }
        }
    }

    private boolean flush(Frame frame, long now) {
        if (window == null) return false;
        Measurement work = frame == null ? window.unattributed : frame.measurement();
        long elapsed = Math.max(0, now - window.last);
        work.nanos += elapsed;
        if (frame != null && frame.ordinaryTicker()) work.tickerNanos += elapsed;
        window.last = Math.max(now, window.last);
        return true;
    }

    private boolean beginWindow(boolean betweenTicks, long now) {
        Limits next = bridge.windowLimits(limits);
        // Short windows may finish between watchdog polls. Check on first use and at every tick.
        if ((!betweenTicks || finished.isEmpty() || next.heapReserveBytes != limits.heapReserveBytes)
                && next.heapReserveBytes > 0 && heapAvailable() < next.heapReserveBytes) {
            freeze("heap", now);
            return false;
        }
        limits = next;
        if (!reserve(768, now)) return false;
        if (!betweenTicks) tick++;
        window = new MutableWindow(finished.size(), tick, betweenTicks, now);
        return true;
    }

    private void endWindow(long now, boolean partial) {
        finishPromotionTime(window, now);
        flush(scopes.peek(), now);
        window.elapsed = window.last - window.start - window.excludedAgentNanos;
        window.partial = partial;
        finished.add(window);
        window = null;
    }

    private boolean expired(long now) {
        if (window == null || now - window.start < limits.hardTickNanos) return false;
        freeze("hard_tick_time", window.start + limits.hardTickNanos);
        return true;
    }

    public static void exit(long generation, long token, boolean failed) {
        LocationRecorder r = recording;
        if (r == null || token == 0 || r.session.generation != generation) return;
        boolean tickEnded = false;
        synchronized (r) {
            if (recording != r) return;
            tickEnded = r.close(token, failed, System.nanoTime());
        }
        if (tickEnded) {
            try {
                r.bridge.tickEnded();
            } catch (Exception | LinkageError error) {
                synchronized (r) { r.fail(error, System.nanoTime()); }
            }
        }
    }

    boolean close(long token, boolean failed, long now) {
        if (scopes.isEmpty() || scopes.peek().token() != token || expired(now)) return false;
        int kind = scopes.peek().kind();
        if (kind == SERVER_TICK || kind == TASK && window.betweenTicks && scopes.size() == 1)
            endWindow(now, failed);
        else flush(scopes.peek(), now);
        scopes.pop();
        if (kind == PROXY_LISTENER) proxyCallbacks.pop();
        return kind == SERVER_TICK;
    }

    public static long token(long generation) {
        LocationRecorder r = recording;
        return r != null && r.session.generation == generation && r.owner == Thread.currentThread() ? r.capture : 0;
    }

    public static void returned(Object result, long generation, long capture, int kind, Object receiver, Object first, Object second) {
        returnedLookup(result, generation, capture, kind, receiver, first, second, null, null, null);
    }

    public static void returnedLookup(Object result, long generation, long capture, int kind, Object receiver,
                                      Object first, Object second, Object state, Object blockEntity, Object context) {
        LocationRecorder r = recording;
        if (r == null || result == null || r.capture != capture || r.session.generation != generation
                || r.owner != Thread.currentThread() || r.resolving) return;
        Binding source = null;
        Point point = null;
        synchronized (r) {
            if (recording != r || r.window == null) return;
            r.resolving = true;
            try {
                long now = System.nanoTime();
                Frame frame = r.scopes.peek();
                if (frame != null && frame.phase() != null) r.phaseTrace.resolve(frame.phase().handler());
                if (kind == WRAP_TASK) {
                    if (r.bridge.isServer(receiver)) r.admit(result, true, now);
                    return;
                } else if (kind == OPTIONAL_HANDLER) {
                    source = r.handlers.get(receiver);
                    if (source == null) return;
                } else {
                    Object world = r.scopes.isEmpty() ? null : r.scopes.peek().world();
                    point = r.bridge.locateLookup(kind, receiver, first, second, state, blockEntity, context, world);
                    if (point == null || !point.exact()) return;
                }
            } catch (Exception | LinkageError error) {
                r.fail(error, System.nanoTime());
            } finally {
                r.resolving = false;
            }
        }
        if (!r.ensureReceiver(result)) return;
        synchronized (r) {
            long now = System.nanoTime();
            if (recording != r || r.window == null || r.expired(now)) return;
            if (source != null) r.observeAlias(result, source, now);
            else r.observe(result, point, now);
        }
    }

    private boolean ensureReceiver(Object target) {
        Class<?> type = target.getClass();
        MutableWindow sample;
        long spent;
        synchronized (this) {
            if (recording != this || window == null) return false;
            if (promotedReceivers.contains(type)) return true;
            long started = System.nanoTime();
            if (expired(started)) return false;
            sample = window;
            flush(scopes.peek(), started);
            sample.promotionStarted = started;
            spent = sample.excludedAgentNanos;
            resolving = true;
        }
        try {
            var promotion = session.promoteReceiver(type, spent, sample.start + limits.hardTickNanos,
                    () -> recording == this, !prepared);
            synchronized (this) {
                if (recording != this || window != sample) return false;
                long now = System.nanoTime();
                if (expired(now)) return false;
                finishPromotionTime(sample, now);
                if (promotion == AgentSession.Promotion.PARTIAL) uninstrumentedReceiverTypes++;
                if (promotion != AgentSession.Promotion.READY && promotion != AgentSession.Promotion.PARTIAL) {
                    freeze(promotion == AgentSession.Promotion.BUDGET ? "receiver_install_budget" : "receiver_install_failed", now);
                    return false;
                }
                promotedReceivers.add(type);
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            synchronized (this) { if (recording == this) fail(error, System.nanoTime()); }
            return false;
        } finally {
            resolving = false;
        }
    }

    private static void finishPromotionTime(MutableWindow window, long now) {
        if (window.promotionStarted == 0) return;
        window.excludedAgentNanos += Math.max(0, now - window.promotionStarted);
        window.last = now;
        window.promotionStarted = 0;
    }

    void observe(Object handler, Point point, long now) {
        Binding existing = handlers.get(handler);
        if (existing != null) existing.observe(point);
        else if (reserve(256, now)) handlers.put(handler, new Binding(point));
    }

    private void observeAlias(Object handler, Binding source, long now) {
        Binding existing = handlers.get(handler);
        if (existing != null) existing.link(source);
        else if (reserve(256, now)) handlers.put(handler, source);
    }

    void admit(Object task, boolean wrapped, long now) {
        Frame frame = scopes.peek();
        Object place = frame == null ? null : frame.place();
        Point caller = frame == null ? null : frame.activeOwner();
        if (task == null) return;
        TaskOrigin prior = tasks.get(task);
        if (prior != null) {
            if (!Objects.equals(prior.place(), place) || !Objects.equals(prior.caller(), caller))
                tasks.put(task, new TaskOrigin(Objects.equals(prior.place(), place) ? place : null,
                        Objects.equals(prior.caller(), caller) ? caller : null));
        } else if (tasks.size() < 8192 && (place != null || wrapped && caller != null)) {
            // Removed tasks release their identity and origin, but the table keeps its capacity.
            if (tasks.size() == taskCapacityCharged) {
                if (!reserve(96, now)) return;
                taskCapacityCharged++;
            }
            // A fresh server TickTask identifies one scheduling occurrence. A raw Runnable
            // can occur repeatedly in a queue, including enqueues outside this capture.
            tasks.put(task, new TaskOrigin(place, wrapped ? caller : null));
        }
    }

    private void fail(Throwable error, long now) {
        System.err.println("[TickSight] Location capture failed: " + error);
        error.printStackTrace(System.err);
        freeze("capture_error", now);
    }
}
