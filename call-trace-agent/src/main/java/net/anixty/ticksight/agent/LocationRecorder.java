package net.anixty.ticksight.agent;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
    public static final String WORLD_CONTEXT = "world_context";
    public static final String FACE_SLOT_HOST = "face_slot_host";
    public static final String BLOCK_MEMBER_HOST = "block_member_host", REGISTRY_PORT_HOST = "registry_port_host",
            ENTITY_DISPATCH_CONTEXT = "dispatched_entity", POSITIONED_NODE_HOST = "positioned_node",
            SIDED_STATE_HOST = "sided_state_source", TRANSFER_SOURCE = "prepared_transfer_source";

    public static boolean mappedContext(Point point) {
        return point != null && point.kind() != null && switch (point.kind()) {
            case FACE_SLOT_HOST, BLOCK_MEMBER_HOST, REGISTRY_PORT_HOST, ENTITY_DISPATCH_CONTEXT, POSITIONED_NODE_HOST, SIDED_STATE_HOST, TRANSFER_SOURCE -> true;
            default -> false;
        };
    }
    public static final int SERVER_TICK = 1, WORLD = 2, ENTITY = 3, BLOCK_ENTITY = 4,
            BLOCK = 5, FLUID = 6, NEIGHBOR = 7, BLOCK_EVENT = 8, CHUNK = 9, RANDOM = 10,
            TASK = 11, WRAP_TASK = 12, CAPABILITY = 13, CACHED_CAPABILITY = 14,
            RECEIVER = 15, RANDOM_FLUID = 16, ADMIT_TASK = 17, CAPABILITY_OWNER = 18, OPTIONAL_HANDLER = 19,
            WORLD_EVENT = 20, NEIGHBOR_STATE = 21, LEVEL_PRE = 22, LEVEL_POST = 23,
            SERVER_PRE = 24, SERVER_POST = 25, HANDLER_BODY = 26, DISPATCH = 27,
            LEVEL_BLOCK_OPERATION = 28, CHUNK_BLOCK_OPERATION = 29, CHUNK_OPERATION = 30,
            LEVEL_BLOCK_ENTITY = 31, BLOCK_INTERACTION = 32, ENTITY_OPERATION = 33, ENDPOINT_ARGUMENT = 34,
            LEVEL_SECTION_OPERATION = 35, EXPLICIT_BLOCK_TARGET = 36, EXPLICIT_WORLD = 37,
            REFLECTED_LISTENER = 38, PROXY_LISTENER = 39, STORAGE_WRAPPER = 40, STORAGE_ARGUMENT = 41,
            EXPLICIT_BLOCK_OPERATION = 42, TICKER_TARGET = 43, PLAYER_TICK = 44, FACE_SLOT_COMPONENT = 45,
            DISPATCHED_ENTITY = 46, REGISTRY_PORT = 47, POSITIONED_NODE = 48, SIDED_STATE_DISPATCH = 49,
            POSITIONED_BATCH = 50, FRESH_TRANSFER = 51, TRANSFER_WORK = 52, SERVICE_GROUP = 53;

    public record LookupDetail(String api, String side, String block, String blockEntity, String entity, String component, String item, String portKey) {
        public LookupDetail(String api, String side, String block, String blockEntity, String entity, String component, String item) {
            this(api, side, block, blockEntity, entity, component, item, null);
        }
        public LookupDetail(String api, String side, String block, String blockEntity, String entity) {
            this(api, side, block, blockEntity, entity, null, null);
        }
    }

    public record Point(String dimension, Integer x, Integer y, Integer z, String kind,
                        String label, Integer entityId, String entityUuid, boolean included, LookupDetail lookup) {
        public Point(String dimension, Integer x, Integer y, Integer z, String kind,
                     String label, Integer entityId, String entityUuid, boolean included) {
            this(dimension, x, y, z, kind, label, entityId, entityUuid, included, null);
        }

        boolean exact() { return x != null && y != null && z != null; }
    }

    public record Limits(long hardTickNanos, long memoryBytes, long heapReserveBytes) {}

    public interface Bridge {
        Point locate(int kind, Object receiver, Object first, Object second, Object world);
        default Point locateLookup(int kind, Object receiver, Object first, Object second, Object state,
                                   Object blockEntity, Object context, Object world) {
            return kind == CAPABILITY_OWNER ? receiver(receiver) : locate(kind, receiver, first, second, world);
        }
        Point receiver(Object receiver);
        /** Current backing inventory of a platform storage operation, independently verified by the game bridge. */
        default Point storageTarget(Object endpoint) { return null; }
        default Point faceSlotHost(Object component) { return null; }
        default Point subscriberHost(Object recipient) {
            Point direct = receiver(recipient);
            return direct != null ? direct : faceSlotHost(recipient);
        }
        default Point portHost(Object port) { return null; }
        default Point positionedNode(Object network, Object level, Object tuple) { return null; }
        default Point sidedStateHost(Object container, Object side, Object callback) { return null; }
        default Point blockMemberHost(Object owner, Object member) { return null; }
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
    /** Capture-local identity of an invoked receiver. The report retains no application objects. */
    public record LogicalOwner(int id, String type) {}
    /** Identifies one manager and the service callback it actually invoked during this capture. */
    public record ServiceGroup(int managerId, String managerType, int serviceId, String serviceType, String operation) {}
    public record ServiceAnchor(String dimension, int x, int y, int z) {}
    public record ServiceAnchors(List<ServiceAnchor> points, boolean truncated) {}
    public record ServiceSubscriber(ServiceAnchor point, String label, String side, int recipients) {}
    public record ServiceSubscribers(int observedRecipients, List<ServiceSubscriber> devices, boolean complete) {}
    public record Work(Point point, String granularity, long nanos, int calls,
                       String phase, Handler handler, String operation, long tickerNanos, Point previousPoint, Point callerPoint,
                       LogicalOwner logicalOwner, ServiceGroup serviceGroup) {
        public Work(Point point, String granularity, long nanos, int calls, String phase, Handler handler,
                    String operation, long tickerNanos, Point previousPoint, Point callerPoint, LogicalOwner logicalOwner) {
            this(point, granularity, nanos, calls, phase, handler, operation, tickerNanos, previousPoint, callerPoint,
                    logicalOwner, null);
        }
        public Work(Point point, String granularity, long nanos, int calls, String phase, Handler handler,
                    String operation, long tickerNanos, Point previousPoint, Point callerPoint) {
            this(point, granularity, nanos, calls, phase, handler, operation, tickerNanos, previousPoint, callerPoint, null);
        }
    }
    public record Origin(Point point, int tasks) {}
    public record Window(int tick, boolean betweenTicks, boolean partial, long elapsedNanos,
                         List<Work> work, List<Origin> origins) {}
    public record MemoryCutoff(long reservedBytes, long requestedBytes, long limitBytes) {}
    public record Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks,
                         List<String> phases, int handlerOverflow, int uninstrumentedReceiverTypes, MemoryCutoff memoryCutoff,
                         boolean logicalOwnerOverflow, Map<Integer, ServiceAnchors> serviceAnchors, boolean serviceGroupOverflow,
                         Map<ServiceGroup, ServiceSubscribers> serviceSubscribers) {
        public Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks, List<String> phases,
                      int handlerOverflow, int uninstrumentedReceiverTypes, MemoryCutoff memoryCutoff, boolean logicalOwnerOverflow) {
            this(windows, cutoff, skippedClasses, hooks, phases, handlerOverflow, uninstrumentedReceiverTypes, memoryCutoff,
                    logicalOwnerOverflow, Map.of(), false, Map.of());
        }
        public Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks, List<String> phases,
                      int handlerOverflow, int uninstrumentedReceiverTypes, MemoryCutoff memoryCutoff) {
            this(windows, cutoff, skippedClasses, hooks, phases, handlerOverflow, uninstrumentedReceiverTypes, memoryCutoff, false);
        }

        public Report(List<Window> windows, String cutoff, int skippedClasses, List<String> hooks,
                      List<String> phases, int handlerOverflow, int uninstrumentedReceiverTypes) {
            this(windows, cutoff, skippedClasses, hooks, phases, handlerOverflow, uninstrumentedReceiverTypes, null, false);
        }
    }

    private record SavedSlice(Point point, Point previous, String phase, Handler handler, String operation, Point caller,
                              LogicalOwner owner, ServiceGroup serviceGroup) {}

    /** One canonical key across windows. Listener names can change until capture ends. */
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
                Point target = slice.place();
                Point caller = target == null || target.included() && target.x() == null ? slice.caller() : null;
                source = new SavedSlice(target, slice.previousPlace(), context == null ? null : context.phase(),
                        handler, context == null ? null : context.operation(), caller, slice.owner(), slice.serviceGroup());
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
                        slice.phase, slice.handler, slice.operation, row.tickerNanos, slice.previous, slice.caller, slice.owner, slice.serviceGroup);
            }
            Point point = (Point) source;
            return new Work(point, granularity(point), row.nanos, row.calls, null, null, null, row.tickerNanos, point, null, null);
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
        Map<Point, Integer> origins = new LinkedHashMap<>();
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
                    Point point = entry.getKey();
                    if (point != null && point.exact() && point.included()) result.add(new Origin(point, entry.getValue()));
                }
                savedOrigins = List.copyOf(result);
                origins = null;
            }
            return savedOrigins;
        }
    }

    private record Frame(long token, Point place, int kind, Object world, PhaseTrace.Context phase,
                         Object key, Measurement measurement, long started, Point previousPlace, boolean ordinaryTicker, Point activeOwner,
                         LogicalOwner logicalOwner) {
        ServiceGroup serviceGroup() { return key instanceof PhaseTrace.Slice slice ? slice.serviceGroup() : null; }
    }
    private static final AtomicLong CAPTURES = new AtomicLong();
    private static volatile LocationRecorder recording;
    private AgentSession session;
    private boolean prepared;
    private final Thread owner = Thread.currentThread();
    private final Bridge bridge;
    private Limits limits;
    private final ArrayDeque<Frame> scopes = new ArrayDeque<>();
    private static final Object NULL_TASK = new Object();
    private final ArrayDeque<Object> runningTasks = new ArrayDeque<>();
    private static final class TransferBatch {
        final Object network, world;
        final long token;
        IdentityHashMap<Object, Object> origins;
        long nodeToken;
        Object tuple;
        TransferBatch(Object network, Object world, long token) {
            this.network = network; this.world = world; this.token = token;
        }
    }
    private final ArrayDeque<TransferBatch> transferBatches = new ArrayDeque<>();
    private int liveTransfers, chargedTransfers;
    private final ArrayList<MutableWindow> finished = new ArrayList<>();
    private Map<Object, WorkKey> workKeys = new HashMap<>();
    private final java.util.Set<Class<?>> promotedReceivers = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final java.util.Set<Object> handlers = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private static final int MAX_LOGICAL_OWNERS = 4096;
    private final IdentityHashMap<Object, LogicalOwner> owners = new IdentityHashMap<>();
    private static final int MAX_SERVICE_GROUPS = 4096, MAX_SERVICE_ANCHORS = 64;
    private static final class ServiceManager {
        final int id;
        final String type;
        final LinkedHashSet<ServiceAnchor> anchors = new LinkedHashSet<>();
        boolean truncated;

        ServiceManager(int id, Object manager) {
            this.id = id;
            this.type = runtimeType(manager);
        }
    }
    private final IdentityHashMap<Object, ServiceManager> serviceManagers = new IdentityHashMap<>();
    private final IdentityHashMap<Object, LogicalOwner> serviceIds = new IdentityHashMap<>();
    private final ArrayList<ServiceManager> managersById = new ArrayList<>();
    private final Map<ServiceGroup, ServiceGroup> serviceGroups = new HashMap<>();
    private record DispatchingService(ServiceGroup group, Object service) {}
    private final ArrayDeque<DispatchingService> dispatchingServices = new ArrayDeque<>();
    private final HashSet<ServiceGroup> inspectedGroups = new HashSet<>();
    private final Map<ServiceGroup, ServiceSubscribers> subscribers = new LinkedHashMap<>();
    private boolean serviceGroupOverflow;
    private record MemberBinding(Object component, OwnedFaceMembers.Member field, boolean blockOwner) {}
    private final IdentityHashMap<Object, MemberBinding> memberBindings = new IdentityHashMap<>();
    private final java.util.Set<Object> indexedComponents = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final java.util.Set<Class<?>> checkedMemberTypes = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean logicalOwnerOverflow;
    private Point lastWorldContext;
    private final IdentityHashMap<Object, Point> tasks = new IdentityHashMap<>();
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
                        Point point = frame.place();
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
        runningTasks.clear();
        transferBatches.clear();
        liveTransfers = 0;
        proxyCallbacks.clear();
        tasks.clear();
        handlers.clear();
        owners.clear();
        serviceManagers.clear();
        serviceIds.clear();
        serviceGroups.clear();
        dispatchingServices.clear();
        inspectedGroups.clear();
        memberBindings.clear();
        indexedComponents.clear();
        checkedMemberTypes.clear();
        promotedReceivers.clear();
        phaseTrace.clear();
    }

    public String cutoff() { return cutoff; }

    public record SampleCursor(long sequence, long frame, Object row) {}

    // Called only by the sampler. Stack walking happens outside the recorder lock.
    public synchronized SampleCursor sampleCursor() {
        Frame frame = scopes.peek();
        if (recording != this || frame == null || resolving) return null;
        Point place = frame.place();
        boolean mapped = place != null && place.included() && place.x() != null
                && !"chunk_scope_overlap".equals(place.kind());
        if (!mapped && !(frame.key() instanceof PhaseTrace.Slice slice && slice.caller() != null)) return null;
        return new SampleCursor(nextToken, frame.token(), frame.measurement());
    }

    public synchronized Object confirmSample(SampleCursor cursor) {
        Frame frame = scopes.peek();
        return recording == this && !resolving && cursor != null && frame != null && cursor.sequence == nextToken
                && cursor.frame == frame.token() && cursor.row == frame.measurement() ? cursor.row : null;
    }

    public static Object sampleKey(Window window, int index) {
        return window.work() instanceof WorkRows rows ? rows.rows.get(index) : null;
    }

    public synchronized boolean reserveSampleStorage(long bytes) {
        return recording == this && reserve(bytes, System.nanoTime());
    }
    static long activeGeneration() {
        LocationRecorder r = recording;
        return r == null ? 0 : r.session.generation;
    }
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
        var anchors = new HashMap<Integer, ServiceAnchors>();
        for (ServiceManager manager : managersById) {
            if (!manager.anchors.isEmpty()) anchors.put(manager.id, new ServiceAnchors(List.copyOf(manager.anchors), manager.truncated));
        }
        return new Report(List.copyOf(result), cutoff, session.transformer().skippedClasses(),
                session.transformer().hooks(), List.copyOf(phases), phaseTrace.overflow(), uninstrumentedReceiverTypes,
                memoryCutoff, logicalOwnerOverflow, Map.copyOf(anchors), serviceGroupOverflow, Map.copyOf(subscribers));
    }

    private static String granularity(Point point) {
        if (point == null || WORLD_CONTEXT.equals(point.kind()) || mappedContext(point)) return "unknown";
        if (!point.included()) return "outside";
        if (point.exact()) return "exact";
        return point.x() != null ? "chunk" : "world";
    }

    public static long enter(long generation, int kind, Object receiver, Object first, Object second) {
        return enterOperation(generation, kind, receiver, first, second, null);
    }

    static long serviceDispatch(long generation, Object manager, Object service, String operation) {
        return enterOperation(generation, SERVICE_GROUP, manager, service, null, operation);
    }

    static void subscriberSnapshot(long generation, Object service) {
        LocationRecorder r = recording;
        if (r == null || r.session.generation != generation || r.owner != Thread.currentThread() || r.resolving) return;
        synchronized (r) {
            if (recording != r) return;
            r.resolving = true;
            try {
                DispatchingService active = r.dispatchingServices.peek();
                if (active == null || active.group == null || active.service != service
                        || !SubscriberRegistry.matchesCallback(service, generation, active.group.operation())) return;
                r.captureSubscribers(service, System.nanoTime(), SubscriberRegistry::snapshot);
            } catch (RuntimeException | LinkageError error) {
                // This optional observation must not break the service callback or its timed children.
            } finally {
                r.resolving = false;
            }
        }
    }

    @FunctionalInterface
    interface SubscriberReader {
        SubscriberRegistry.Snapshot read(Object service, long generation, int limit);
    }

    void captureSubscribers(Object service, long now, SubscriberReader reader) {
        Frame frame = scopes.peek();
        DispatchingService active = dispatchingServices.peek();
        if (frame == null || active == null || active.group == null || active.service != service
                || frame.serviceGroup() != active.group || expired(now)) return;
        ServiceGroup group = active.group;
        if (inspectedGroups.contains(group)) return;
        if (!reserve(96, now)) return;
        inspectedGroups.add(group);
        try {
            final int limit = 128;
            SubscriberRegistry.Snapshot snapshot = reader.read(service, session.generation, limit);
            if (snapshot == null) return;
            var seen = new IdentityHashMap<Object, Boolean>();
            record Host(ServiceAnchor point, String label, String side) {}
            var counts = new LinkedHashMap<Host, Integer>();
            boolean complete = snapshot.complete();
            for (var recipient : snapshot.recipients()) {
                Object callback = recipient.callback();
                if (callback == null || seen.containsKey(callback)) continue;
                if (seen.size() == limit) { complete = false; break; }
                seen.put(callback, Boolean.TRUE);
                Point point = subscriberPoint(callback);
                if (point == null && recipient.enclosing() != null) point = subscriberPoint(recipient.enclosing());
                if (point == null || !point.included() || !point.exact() || point.dimension() == null) continue;
                var location = new ServiceAnchor(point.dimension(), point.x(), point.y(), point.z());
                LookupDetail lookup = point.lookup();
                String label = point.label();
                if (lookup != null) {
                    if (lookup.item() != null) label = lookup.item();
                    else if (lookup.component() != null) label = lookup.component();
                }
                var host = new Host(location, label, lookup == null ? null : lookup.side());
                counts.merge(host, 1, Integer::sum);
            }
            if (!reserve(160L + 256L * counts.size(), now)) return;
            var devices = new ArrayList<ServiceSubscriber>(counts.size());
            counts.forEach((host, count) -> devices.add(new ServiceSubscriber(host.point, host.label, host.side, count)));
            subscribers.put(group, new ServiceSubscribers(seen.size(), List.copyOf(devices), complete));
        } finally {
            resumeAfterHostCheck(frame, now);
        }
    }

    private Point subscriberPoint(Object candidate) {
        try {
            return bridge.subscriberHost(candidate);
        } catch (RuntimeException | LinkageError inaccessible) {
            return null;
        }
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
                    if (receiver != null && r.handlers.contains(receiver)) kind = RECEIVER;
                    else if (!resolve) return 0;
                }
                if (kind == RECEIVER && !resolve && !r.bridge.mayBeReceiver(receiver) && !r.handlers.contains(receiver)
                        && (r.memberBindings.isEmpty() || r.memberBindings.get(receiver) == null)) return 0;
                if (kind == RECEIVER && !resolve && parent != null && parent.place() != null && parent.place().equals(parent.activeOwner())
                        && (parent.phase() == null || parent.phase().phase().equals("SERVER_TICK"))
                        && !r.handlers.contains(receiver) && r.bridge.sameReceiverPoint(receiver, parent.place())) return 0;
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
            Object item = first == null ? NULL_TASK : first;
            if (!bridge.isServer(receiver)) return 0;
            // Both the overriding doRunTask and its immediate super call can carry the same item.
            // Pumping a different item must open a new source boundary, even before delegate dispatch.
            if (scopes.peek() != null && scopes.peek().kind() == TASK && runningTasks.peek() == item) return 0;
            if (window == null && !beginWindow(true, nanos)) return 0;
            Point source = tasks.remove(first);
            if (source != null) {
                if (!window.origins.containsKey(source) && !reserve(256, nanos)) return 0;
                window.origins.merge(source, 1, Integer::sum);
            }
            Frame parent = scopes.peek();
            String enclosing = parent == null ? "BETWEEN_TASKS" : parent.phase() == null ? "SERVER_TICK" : parent.phase().phase();
            var phase = new PhaseTrace.Context(enclosing, null, null);
            // Running an item from a queue is a task boundary even if the event loop
            // was pumped synchronously by an unrelated spatial frame.
            long token = push(null, kind, nanos, null, phase, source, null);
            if (token != 0) runningTasks.push(item);
            return token;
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
        if (kind == SERVICE_GROUP) {
            if (parent == null || receiver == null || first == null || operation == null) return 0;
            ServiceGroup group = serviceGroup(receiver, first, operation, nanos);
            if (window == null) return 0; // A new group can exhaust the capture budget.
            Point target = bridge.mayBeReceiver(first) ? bridge.receiver(first) : null;
            nanos = resumeAfterHostCheck(parent, nanos);
            // A service invocation has its own receiver. Anchors previously visited by this manager
            // cannot locate this work. A separately proven enclosing caller remains a caller only.
            long token = push(target == null ? worldScope(parent) : target, kind, nanos, parent.world(), operation(phase, operation),
                    parent.activeOwner(), parent.logicalOwner(), group);
            if (token != 0) dispatchingServices.push(new DispatchingService(group, first));
            return token;
        }
        Object device = kind == BLOCK_ENTITY ? first : kind == RECEIVER || kind == TICKER_TARGET ? receiver : null;
        if (device != null && OwnedFaceMembers.hasMembers(device.getClass(), session.generation)
                && !indexedComponents.contains(device) && OwnedFaceMembers.isDeviceClass(device.getClass())) {
            indexMembers(device, nanos, true);
            nanos = resumeAfterHostCheck(parent, nanos);
        }
        if (kind == DISPATCHED_ENTITY) {
            if (parent == null || parent.activeOwner() != null
                    || parent.place() != null && parent.place().x() != null && !mappedContext(parent.place())) return 0;
            Point entity = bridge.locate(kind, receiver, first, null, parent.world());
            nanos = resumeAfterHostCheck(parent, nanos);
            if (entity == null && !mappedContext(parent.place())) return 0;
            return push(entity, kind, nanos, first, operation(phase, operation), null,
                    receiver == null ? null : logicalOwner(receiver, nanos));
        }
        if (kind == POSITIONED_BATCH) {
            if (parent == null || receiver == null || parent.activeOwner() != null
                    || parent.place() != null && parent.place().x() != null && !mappedContext(parent.place())) return 0;
            long token = push(worldScope(parent), kind, nanos, first, operation(phase, operation), null, logicalOwner(receiver, nanos));
            if (token != 0) transferBatches.push(new TransferBatch(receiver, first, token));
            return token;
        }
        if (kind == FRESH_TRANSFER) {
            TransferBatch batch = transferBatches.peek();
            if (receiver != null && receiver.getClass() == first && batch != null && batch.tuple != null
                    && parent != null && parent.token() == batch.nodeToken) {
                if (batch.origins == null) batch.origins = new IdentityHashMap<>();
                if (batch.origins.containsKey(receiver)) batch.origins.put(receiver, null);
                else if (liveTransfers < MAX_LOGICAL_OWNERS) {
                    if (liveTransfers == chargedTransfers) {
                        if (!reserve(96, nanos)) return 0;
                        chargedTransfers++;
                    }
                    liveTransfers++;
                    batch.origins.put(receiver, batch.tuple);
                }
                resumeAfterHostCheck(parent, nanos);
            }
            return 0;
        }
        if (kind == TRANSFER_WORK) {
            TransferBatch batch = transferBatches.peek();
            Object origin = batch == null || batch.origins == null ? null : batch.origins.get(receiver);
            if (origin != null && parent != null && parent.token() == batch.token) {
                Point p = bridge.positionedNode(batch.network, batch.world, origin);
                nanos = resumeAfterHostCheck(parent, nanos);
                if (p != null) {
                    Point source = new Point(p.dimension(), p.x(), p.y(), p.z(), TRANSFER_SOURCE, p.label(),
                            p.entityId(), p.entityUuid(), p.included(), p.lookup());
                    return push(source, kind, nanos, batch.world, operation(phase, operation), null, parent.logicalOwner());
                }
            }
            kind = RECEIVER;
        }
        if (kind == POSITIONED_NODE || kind == SIDED_STATE_DISPATCH) {
            if (parent == null || parent.activeOwner() != null
                    || parent.place() != null && parent.place().x() != null && !mappedContext(parent.place())) return 0;
            Point host = kind == POSITIONED_NODE ? bridge.positionedNode(receiver, first, second)
                    : bridge.sidedStateHost(first, second, receiver);
            nanos = resumeAfterHostCheck(parent, nanos);
            if (host == null && !mappedContext(parent.place())) return 0;
            long token = push(host, kind, nanos, kind == POSITIONED_NODE ? first : parent.world(),
                    operation(phase, operation), null, parent.logicalOwner());
            TransferBatch batch = transferBatches.peek();
            if (kind == POSITIONED_NODE && host != null && token != 0 && batch != null
                    && parent.token() == batch.token && batch.network == receiver && batch.world == first) {
                batch.tuple = second;
                batch.nodeToken = token;
            }
            return token;
        }
        if (kind == REGISTRY_PORT) {
            if (parent == null || parent.activeOwner() != null || parent.place() != null && parent.place().x() != null
                    && !REGISTRY_PORT_HOST.equals(parent.place().kind())) return 0;
            Point host = bridge.portHost(receiver);
            nanos = resumeAfterHostCheck(parent, nanos);
            if (host == null && (parent.place() == null || !REGISTRY_PORT_HOST.equals(parent.place().kind()))) return 0;
            return push(host, kind, nanos, parent.world(), operation(phase, operation), null, parent.logicalOwner());
        }
        if (kind == FACE_SLOT_COMPONENT) {
            // More precise target or caller evidence already locates this interval.
            if (parent == null || parent.activeOwner() != null
                    || parent.place() != null && parent.place().x() != null && !mappedContext(parent.place())) return 0;
            Point host = bridge.faceSlotHost(receiver);
            if (host != null) indexMembers(receiver, nanos, false);
            nanos = resumeAfterHostCheck(parent, nanos);
            if (host == null && !mappedContext(parent.place())) {
                if (!handlers.contains(receiver)) return 0;
                kind = RECEIVER;
            } else {
                Point place = host == null ? worldScope(parent) : host;
                return push(place, kind, nanos, parent.world(), operation(phase, operation), null, logicalOwner(receiver, nanos));
            }
        }
        if (kind == RECEIVER || kind == ENDPOINT_ARGUMENT || kind == STORAGE_WRAPPER || kind == STORAGE_ARGUMENT) {
            Object target = kind == ENDPOINT_ARGUMENT || kind == STORAGE_ARGUMENT ? first : receiver;
            Point point = bridge.receiver(target);
            if (point == null && (kind == STORAGE_WRAPPER || kind == STORAGE_ARGUMENT)) point = bridge.storageTarget(target);
            if (point == null && kind == RECEIVER && !memberBindings.isEmpty() && parent.activeOwner() == null
                    && (parent.place() == null || parent.place().x() == null || mappedContext(parent.place()))) {
                MemberBinding binding = memberBindings.get(target);
                if (binding != null) {
                    boolean retained = binding.field().stillReferences(binding.component(), target);
                    Point host = !retained ? null : binding.blockOwner() ? bridge.blockMemberHost(binding.component(), target)
                            : bridge.faceSlotHost(binding.component());
                    if (!retained) memberBindings.put(target, null);
                    nanos = resumeAfterHostCheck(parent, nanos);
                    if (host != null)
                        return push(host, kind, nanos, parent.world(), operation(phase, operation), null, logicalOwner(target, nanos));
                    // This formerly hosted receiver can be called within a different component after detachment.
                    if (mappedContext(parent.place()))
                        return push(null, kind, nanos, parent.world(), operation(phase, operation), null, logicalOwner(target, nanos));
                }
            }
            // A lookup identifies its returned object. Its former address cannot locate later work.
            boolean boundReceiver = (kind == RECEIVER || kind == STORAGE_WRAPPER) && handlers.contains(target);
            if (point == null && kind == RECEIVER && !boundReceiver && !bridge.mayBeReceiver(target)) return 0;
            Point location = point != null ? point : worldScope(parent);
            LogicalOwner owner = boundReceiver ? logicalOwner(target, nanos) : parent.logicalOwner();
            // Existing ordinary ticker rows retain their compact format. New typed
            // endpoints are separated even in the middle of the ordinary server tick.
            PhaseTrace.Context detail = kind == RECEIVER && (phase == null || phase.phase().equals("SERVER_TICK"))
                    ? phase : operation(phase, operation);
            if (Objects.equals(parent.place(), location) && Objects.equals(parent.phase(), detail)
                    && Objects.equals(parent.logicalOwner(), owner)
                    && (kind != RECEIVER || Objects.equals(parent.activeOwner(), point))) return 0;
            return push(location, kind, nanos, parent.world(), detail, parent.activeOwner(), owner);
        }
        Object world = parent == null ? null : parent.world();
        String boundary = PhaseTrace.phase(kind);
        if (boundary != null) {
            boolean level = kind == LEVEL_PRE || kind == LEVEL_POST;
            Point point = level ? bridge.locate(WORLD_EVENT, receiver, first, second, world) : null;
            return push(worldContext(point), kind, nanos, level ? first : null, new PhaseTrace.Context(boundary, null, null));
        }
        Point point = bridge.locate(kind == PLAYER_TICK ? ENTITY_OPERATION : kind, receiver, first, second, world);
        if (kind == WORLD_EVENT) point = worldContext(point);
        Object nextWorld = switch (kind) {
            case WORLD -> receiver;
            case WORLD_EVENT, EXPLICIT_WORLD, TICKER_TARGET -> first;
            default -> world;
        };
        PhaseTrace.Context detail = operation != null ? operation(phase, operation)
                : phase == null || point == null || !point.exact() && point.x() == null ? phase : operation(phase, point.kind());
        return push(point, kind, nanos, nextWorld, detail);
    }

    // Both cold schema checks and live membership validation are profiler work. Leave them out
    // of the current window before starting the game interval for this callback.
    private long resumeAfterHostCheck(Frame parent, long started) {
        if (recording != this || window == null) return started;
        flush(parent, started);
        long end = Math.max(window.last, System.nanoTime());
        window.excludedAgentNanos += end - window.last;
        window.last = end;
        return end;
    }

    private void indexMembers(Object component, long now, boolean blockOwner) {
        if (indexedComponents.size() >= MAX_LOGICAL_OWNERS || indexedComponents.contains(component)) return;
        var fields = OwnedFaceMembers.members(component.getClass(), session.generation);
        if (fields.isEmpty() || !reserve(96, now)) return;
        indexedComponents.add(component);
        for (var field : fields) {
            Object member = field.read(component);
            if (member == null) continue;
            if (memberBindings.containsKey(member)) {
                memberBindings.put(member, null); // Ambiguous for the rest of this recording.
            } else if (memberBindings.size() < MAX_LOGICAL_OWNERS && reserve(160, now)) {
                memberBindings.put(member, new MemberBinding(component, field, blockOwner));
                // A component first seen after preparation can expose an inherited implementation.
                // Request missing hooks for the next refresh without retransformation in this callback.
                if (recording == this && checkedMemberTypes.add(member.getClass())
                        && session.promoteReceiver(member.getClass(), 0, Long.MAX_VALUE, () -> recording == this, false)
                        != AgentSession.Promotion.READY) uninstrumentedReceiverTypes++;
            }
        }
    }

    private static PhaseTrace.Context operation(PhaseTrace.Context phase, String name) {
        return phase == null ? new PhaseTrace.Context("SERVER_TICK", null, name)
                : new PhaseTrace.Context(phase.phase(), phase.handler(), name);
    }

    private long push(Point place, int kind, long nanos) {
        return push(place, kind, nanos, null, null);
    }

    private long push(Point place, int kind, long nanos, Object world, PhaseTrace.Context phase) {
        Frame parent = scopes.peek();
        Point caller = parent == null ? null : parent.activeOwner();
        if (kind == LEVEL_PRE || kind == LEVEL_POST || kind == SERVER_PRE || kind == SERVER_POST
                || kind == WORLD || kind == WORLD_EVENT) caller = null;
        return push(place, kind, nanos, world, phase, caller, parent == null ? null : parent.logicalOwner());
    }

    private long push(Point place, int kind, long nanos, Object world, PhaseTrace.Context phase, Point caller, LogicalOwner logicalOwner) {
        Frame parent = scopes.peek();
        ServiceGroup group = parent == null || kind == TASK ? null : parent.serviceGroup();
        return push(place, kind, nanos, world, phase, caller, logicalOwner, group);
    }

    private long push(Point place, int kind, long nanos, Object world, PhaseTrace.Context phase, Point caller,
                      LogicalOwner logicalOwner, ServiceGroup group) {
        Frame parent = scopes.peek();
        Object parentKey = parent == null ? null : parent.key();
        if (!flush(parent, nanos)) return 0;
        if (group != null && !observeServiceAnchor(group, place, nanos)) return 0;
        Point previous = kind >= LEVEL_BLOCK_OPERATION || kind == DISPATCH || kind == SERVER_PRE || kind == SERVER_POST
                || kind == CAPABILITY || kind == CACHED_CAPABILITY || kind == CAPABILITY_OWNER
                ? parent == null ? null : parent.previousPlace() : place;
        Point fixed = place;
        Point fallback = caller != null && caller.included()
                && (fixed == null || fixed.x() == null && fixed.included()) ? caller : null;
        Object key = phase == null && fallback == null && logicalOwner == null && group == null ? place
                : new PhaseTrace.Slice(place, previous, phase, fallback, logicalOwner, group);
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
        if (fixed != null && !WORLD_CONTEXT.equals(fixed.kind())
                && (!fixed.included() || caller != null && !Objects.equals(caller.dimension(), fixed.dimension()))
                || kind == EXPLICIT_WORLD && fixed == null) owner = null;
        if (spatialOwner(kind, fixed)) owner = fixed;
        scopes.push(new Frame(token, place, kind, world, phase, key, row, nanos, previous, ordinary, owner, logicalOwner));
        return token;
    }

    private static boolean spatialOwner(int kind, Point fixed) {
        if (fixed == null || !fixed.exact() || mappedContext(fixed)) return false;
        return switch (kind) {
            case ENTITY, ENTITY_OPERATION, PLAYER_TICK, BLOCK_ENTITY, TICKER_TARGET, RECEIVER, RANDOM, SERVICE_GROUP -> true;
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
                    long token = r.push(r.worldScope(parent), PROXY_LISTENER, now, parent.world(), parent.phase(),
                            parent.activeOwner(), r.logicalOwner(delegate, now));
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
        return pushDelegate(delegate, parent, new PhaseTrace.Context(parent.phase().phase(), handler, null), now);
    }

    private Point worldScope(Frame parent) {
        Point place = parent.place();
        return place != null && place.x() == null ? worldContext(place) : null;
    }

    // The event's dimension describes where the invocation was observed. An opaque delegate may work in any world.
    private Point worldContext(Point point) {
        if (point == null || point.dimension() == null) return null;
        if (WORLD_CONTEXT.equals(point.kind()) && point.included()) return point;
        if (lastWorldContext == null || !lastWorldContext.dimension().equals(point.dimension()))
            lastWorldContext = new Point(point.dimension(), null, null, null, WORLD_CONTEXT, "Level context", null, null, true);
        return lastWorldContext;
    }

    private LogicalOwner logicalOwner(Object receiver, long now) {
        LogicalOwner known = owners.get(receiver);
        if (known != null) return known;
        if (owners.size() >= MAX_LOGICAL_OWNERS) {
            logicalOwnerOverflow = true;
            return null;
        }
        if (!reserve(192, now)) return null;
        var owner = new LogicalOwner(owners.size() + 1, runtimeType(receiver));
        owners.put(receiver, owner);
        return owner;
    }

    private static String runtimeType(Object value) {
        String type = value.getClass().getName();
        int suffix = type.indexOf('/');
        return suffix < 0 ? type : type.substring(0, suffix);
    }

    private ServiceGroup serviceGroup(Object manager, Object service, String operation, long now) {
        ServiceManager entry = serviceManagers.get(manager);
        LogicalOwner serviceId = serviceIds.get(service);
        boolean atLimit = serviceGroups.size() >= MAX_SERVICE_GROUPS;
        if (atLimit && (entry == null || serviceId == null)) {
            serviceGroupOverflow = true;
            return null;
        }
        if (entry == null) {
            if (!reserve(320, now)) return null;
            entry = new ServiceManager(managersById.size() + 1, manager);
            serviceManagers.put(manager, entry);
            managersById.add(entry);
        }
        if (serviceId == null) {
            if (!reserve(96, now)) return null;
            serviceId = new LogicalOwner(serviceIds.size() + 1, runtimeType(service));
            serviceIds.put(service, serviceId);
        }
        var key = new ServiceGroup(entry.id, entry.type, serviceId.id(), serviceId.type(), operation);
        ServiceGroup known = serviceGroups.get(key);
        if (known != null) return known;
        if (atLimit) {
            serviceGroupOverflow = true;
            return null;
        }
        if (!reserve(192, now)) return null;
        serviceGroups.put(key, key);
        return key;
    }

    private boolean observeServiceAnchor(ServiceGroup group, Point point, long now) {
        if (point == null || !point.included() || !point.exact() || point.dimension() == null
                || point.kind() == null || point.entityId() != null || point.entityUuid() != null) return true;
        // A queried block position, an enclosing caller, and an event's dimension are not device evidence.
        switch (point.kind()) {
            case "block_entity", "inventory", FACE_SLOT_HOST, BLOCK_MEMBER_HOST, REGISTRY_PORT_HOST,
                 POSITIONED_NODE_HOST, SIDED_STATE_HOST, TRANSFER_SOURCE -> {}
            default -> { return true; }
        }
        ServiceManager manager = managersById.get(group.managerId() - 1);
        if (manager.truncated) return true;
        var anchor = new ServiceAnchor(point.dimension(), point.x(), point.y(), point.z());
        if (manager.anchors.contains(anchor)) return true;
        if (manager.anchors.size() >= MAX_SERVICE_ANCHORS) manager.truncated = true;
        else {
            if (!reserve(160, now)) return false;
            manager.anchors.add(anchor);
        }
        return true;
    }

    private long pushDelegate(Object delegate, Frame parent, PhaseTrace.Context phase, long now) {
        Point point = bridge.mayBeReceiver(delegate) ? bridge.receiver(delegate) : null;
        // A callback's argument, captured fields, and previously observed lookup address do not locate its receiver.
        return push(point == null ? worldScope(parent) : point, DISPATCH, now, parent.world(), phase,
                point == null ? parent.activeOwner() : point, logicalOwner(delegate, now));
    }

    static long callback(long generation, Object delegate, String operation) {
        LocationRecorder r = recording;
        if (r == null || delegate == null || r.session.generation != generation || r.owner != Thread.currentThread() || r.resolving)
            return 0;
        synchronized (r) {
            Frame parent = r.scopes.peek();
            if (recording != r || parent == null || parent.phase() == null) return 0;
            String phase = parent.phase().phase();
            if (!phase.equals("LEVEL_PRE") && !phase.equals("LEVEL_POST") && !phase.equals("SERVER_PRE") && !phase.equals("SERVER_POST"))
                return 0;
            long now = System.nanoTime();
            if (r.expired(now)) return 0;
            r.resolving = true;
            try {
                return r.pushDelegate(delegate, parent, operation(parent.phase(), operation), now);
            } catch (RuntimeException | LinkageError error) {
                r.fail(error, now);
                return 0;
            } finally {
                r.resolving = false;
            }
        }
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
                var phase = new PhaseTrace.Context(parent.phase().phase(), handler, null);
                return r.pushDelegate(delegate, parent, phase, now);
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
        if (kind == SERVICE_GROUP) dispatchingServices.pop();
        if (kind == POSITIONED_BATCH) {
            TransferBatch completed = transferBatches.pop();
            if (completed.origins != null) liveTransfers -= completed.origins.size();
        } else if (kind == POSITIONED_NODE) {
            TransferBatch batch = transferBatches.peek();
            if (batch != null && batch.nodeToken == token) {
                batch.tuple = null;
                batch.nodeToken = 0;
            }
        }
        if (kind == PROXY_LISTENER) proxyCallbacks.pop();
        if (kind == TASK) runningTasks.pop();
        return kind == SERVER_TICK;
    }

    public static long token(long generation) {
        LocationRecorder r = recording;
        return r != null && r.session.generation == generation && r.owner == Thread.currentThread() ? r.capture : 0;
    }

    public static long enterLookup(long generation, int kind, Object receiver, Object first, Object second,
                                   Object state, Object blockEntity, Object context) {
        LocationRecorder r = recording;
        if (r == null || r.session.generation != generation || r.owner != Thread.currentThread() || r.resolving) return 0;
        synchronized (r) {
            Frame parent = r.scopes.peek();
            if (recording != r || parent == null) return 0;
            long now = System.nanoTime();
            if (r.expired(now)) return 0;
            r.resolving = true;
            try {
                if (parent.phase() != null) r.phaseTrace.resolve(parent.phase().handler());
                Point point = r.bridge.locateLookup(kind, receiver, first, second, state, blockEntity, context, parent.world());
                return r.push(point, kind, now, parent.world(), operation(parent.phase(), "capability lookup"));
            } catch (RuntimeException | LinkageError error) {
                r.fail(error, now);
                return 0;
            } finally {
                r.resolving = false;
            }
        }
    }

    public static void returned(Object result, long generation, long capture, int kind, Object receiver, Object first, Object second) {
        returnedLookup(result, generation, capture, kind, receiver, first, second, null, null, null);
    }

    public static void returnedLookup(Object result, long generation, long capture, int kind, Object receiver,
                                      Object first, Object second, Object state, Object blockEntity, Object context) {
        LocationRecorder r = recording;
        if (r == null || result == null || r.capture != capture || r.session.generation != generation
                || r.owner != Thread.currentThread() || r.resolving) return;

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
                }
                if (r.handlers.contains(result)) return;
                if (kind == OPTIONAL_HANDLER) {
                    if (!r.handlers.contains(receiver)) return;
                } else {
                    if (frame == null || frame.kind() != kind || frame.place() == null || !frame.place().exact()) return;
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
            r.observe(result, now);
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

    void observe(Object handler, long now) {
        if (!handlers.contains(handler) && reserve(96, now)) handlers.add(handler);
    }

    void admit(Object task, boolean wrapped, long now) {
        Frame frame = scopes.peek();
        Point caller = frame == null ? null : frame.activeOwner();
        if (task == null) return;
        Point prior = tasks.get(task);
        if (prior != null) {
            if (!prior.equals(caller)) tasks.remove(task);
            return;
        }
        // Only a freshly wrapped TickTask identifies this scheduling occurrence. A raw Runnable
        // may already be queued by another producer, even before recording began.
        if (!wrapped || caller == null || !caller.included() || tasks.size() >= 8192) return;
        if (tasks.size() == taskCapacityCharged) {
            if (!reserve(96, now)) return;
            taskCapacityCharged++;
        }
        tasks.put(task, caller);
    }

    private void fail(Throwable error, long now) {
        System.err.println("[TickSight] Location capture failed: " + error);
        error.printStackTrace(System.err);
        freeze("capture_error", now);
    }
}
