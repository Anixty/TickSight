package net.anixty.ticksight.agent;

import java.util.List;
import java.util.Objects;
import static net.anixty.ticksight.agent.LocationRecorder.*;

/** Drives the recorder's normal stack and binding operations with deterministic nanoseconds. */
final class LocationCallerRegression {
    private static final long MS = 1_000_000L;
    private final Object server = new Object();
    private final Point a = exact("one", 1, "entity", true);
    private final Point b = exact("one", 2, "block_entity", true);
    private final Point c = exact("one", 3, "block_entity", true);
    private final Object unseen = new Object();
    private Point currentFaceHost;
    private Point currentNode;
    private Limits nextLimits;
    private final Bridge bridge = new Bridge() {
        public Limits windowLimits(Limits previous) { return nextLimits == null ? previous : nextLimits; }
        public boolean isServer(Object candidate) { return candidate == server; }
        public void tickStarted(int tick, long millis, long nanos) {}
        public void tickEnded() {}
        public Point receiver(Object receiver) { return receiver instanceof Point p ? p : null; }
        public boolean mayBeReceiver(Object receiver) { return receiver instanceof Point; }
        public Point faceSlotHost(Object component) { return component == unseen ? currentFaceHost : null; }
        public Point positionedNode(Object network, Object level, Object tuple) { return tuple == unseen ? currentNode : null; }
        public Point locate(int kind, Object receiver, Object first, Object second, Object world) {
            return first instanceof Point p ? p : null;
        }
    };
    private final LocationRecorder recorder;
    private long now;

    private LocationCallerRegression() { this(128_000_000); }
    private LocationCallerRegression(long budget) {
        recorder = new LocationRecorder(bridge, 1_000 * MS, budget, 0);
    }

    static void run() {
        new LocationCallerRegression().exclusive();
        new LocationCallerRegression().hostedCallback();
        new LocationCallerRegression().preparedTransfers();
        new LocationCallerRegression().historicalEndpoint();
        new LocationCallerRegression().tasks();
        new LocationCallerRegression().nestedTasks();
        new LocationCallerRegression(3 * 768).memoryCutoff();
        new LocationCallerRegression(768).windowLimitChanges();
    }

    private void windowLimitChanges() {
        long first = open(SERVER_TICK, null, null);
        nextLimits = new Limits(1_000 * MS, 16_384, 0);
        recorder.close(first, false, now += MS);
        long task = open(TASK, unseen, null);
        recorder.close(task, false, now += MS);
        nextLimits = new Limits(1_000 * MS, 768, 0);
        if (recorder.open(SERVER_TICK, server, null, null, null, now) != 0)
            throw new AssertionError("lowered budget ignored");
        var data = recorder.result();
        if (!"memory".equals(data.cutoff()) || data.windows().size() != 2 || !data.windows().get(1).betweenTicks())
            throw new AssertionError("live window limit lost the preceding tick or task");
        MemoryCutoff stop = data.memoryCutoff();
        if (stop == null || stop.reservedBytes() <= 768 || stop.requestedBytes() != 768 || stop.limitBytes() != 768)
            throw new AssertionError("wrong counters at reduced window limit: " + stop);
    }

    private static Point exact(String dimension, int x, String kind, boolean included) {
        boolean entity = kind.equals("entity");
        return new Point(dimension, x, 70, 9, kind, kind, entity ? 45 : null, entity ? "entity-uuid" : null, included);
    }

    private long open(int kind, Object first, String operation) {
        long token = recorder.open(kind, kind == RECEIVER ? first : server, first, null, operation, now);
        if (token == 0) throw new AssertionError("missing scope: " + kind + " " + operation);
        return token;
    }

    private void interval(int kind, Object first, String op, int millis) {
        long token = open(kind, first, op);
        now += millis * MS;
        recorder.close(token, false, now);
    }

    private void preparedTransfers() {
        Object wrapper = new Object();
        long tick = open(SERVER_TICK, null, null);
        currentNode = exact("one", 4, POSITIONED_NODE_HOST, true);
        long batch = recorder.open(POSITIONED_BATCH, server, server, null, "batch", now);
        long node = recorder.open(POSITIONED_NODE, server, server, unseen, "node", now);
        if (batch == 0 || node == 0) throw new AssertionError("missing batch or node");
        recorder.open(FRESH_TRANSFER, wrapper, wrapper.getClass(), null, null, now);
        recorder.close(node, false, now += MS);
        long transfer = recorder.open(TRANSFER_WORK, wrapper, null, null, "transfer", now);
        if (transfer == 0) throw new AssertionError("fresh operation lost its verified source");
        recorder.close(transfer, false, now += 3 * MS);
        currentNode = null;
        if (recorder.open(TRANSFER_WORK, wrapper, null, null, "removed", now) != 0)
            throw new AssertionError("detached source retained");
        recorder.close(batch, true, now);
        currentNode = exact("one", 4, POSITIONED_NODE_HOST, true);
        batch = recorder.open(POSITIONED_BATCH, server, server, null, "next batch", now);
        if (recorder.open(TRANSFER_WORK, wrapper, null, null, "reused", now) != 0)
            throw new AssertionError("previous batch leaked");
        recorder.close(batch, false, now);
        recorder.close(tick, false, now);
        var window = recorder.result().windows().get(0);
        checkTotal(window, 4);
        var row = window.work().stream().filter(w -> "transfer".equals(w.operation())).findFirst().orElseThrow();
        if (row.nanos() != 3 * MS || !row.granularity().equals("unknown") || !row.point().kind().equals(TRANSFER_SOURCE)
                || row.callerPoint() != null) throw new AssertionError("incorrect transfer attribution: " + row);
    }

    private void hostedCallback() {
        long tick = open(SERVER_TICK, null, null);
        currentFaceHost = exact("one", 9, FACE_SLOT_HOST, true);
        long hosted = recorder.open(FACE_SLOT_COMPONENT, unseen, null, null, "face", now);
        if (hosted == 0) throw new AssertionError("verified component was not recorded");
        now += 4 * MS;
        interval(LEVEL_BLOCK_OPERATION, b, "direct", 2);
        var task = new Object();
        recorder.admit(task, true, now);
        currentFaceHost = null;
        long missing = recorder.open(FACE_SLOT_COMPONENT, unseen, null, null, "removed", now);
        if (missing == 0) throw new AssertionError("stale nested member inherited the outer face");
        recorder.close(missing, false, now += 3 * MS);
        recorder.close(hosted, false, now);
        recorder.close(tick, false, now);
        long queued = open(TASK, task, null);
        recorder.close(queued, false, now += MS);
        var windows = recorder.result().windows();
        checkTotal(windows.get(0), 9);
        check(windows.get(0), "direct", 2, b, null);
        check(windows.get(0), "removed", 3, null, null);
        Work face = windows.get(0).work().stream().filter(w -> "face".equals(w.operation())).findFirst().orElseThrow();
        if (!face.granularity().equals("unknown") || !FACE_SLOT_HOST.equals(face.point().kind()) || face.callerPoint() != null
                || face.nanos() != 4 * MS || !windows.get(1).origins().isEmpty())
            throw new AssertionError("host became a target or submission source: " + face);
    }

    private void exclusive() {
        long tick = open(SERVER_TICK, null, null);
        long actor = open(ENTITY, a, null);
        interval(LEVEL_BLOCK_OPERATION, b, "direct", 4);
        long endpoint = open(ENDPOINT_ARGUMENT, b, "address");
        interval(ENDPOINT_ARGUMENT, unseen, "addressChild", 2);
        long owner = open(RECEIVER, b, null);
        interval(ENDPOINT_ARGUMENT, unseen, "ownerChild", 3);
        recorder.close(owner, true, now);
        recorder.close(endpoint, false, now);
        interval(ENDPOINT_ARGUMENT, unseen, "resumed", 5);
        Point otherWorld = new Point("two", null, null, null, "world", "other", null, null, true);
        long explicit = open(EXPLICIT_WORLD, otherWorld, "crossWorld");
        now += 6 * MS;
        interval(ENDPOINT_ARGUMENT, unseen, "acrossBoundary", 1);
        recorder.close(explicit, false, now);
        long world = open(WORLD, otherWorld, null);
        interval(ENDPOINT_ARGUMENT, unseen, "worldTick", 1);
        recorder.close(world, false, now);
        Point chunk = new Point("one", 16, null, 0, "chunk", "chunk", null, null, true);
        interval(CHUNK, chunk, "chunk", 1);
        Point overlap = new Point("one", 0, null, 0, "chunk_scope_overlap", "overlap", null, null, true);
        interval(CHUNK, overlap, "overlap", 1);
        Point outside = exact("one", 10, "block_entity", false);
        long external = open(RECEIVER, outside, null);
        now += MS;
        interval(ENDPOINT_ARGUMENT, unseen, "outsideChild", 1);
        recorder.close(external, false, now);
        recorder.close(actor, false, now);
        interval(ENDPOINT_ARGUMENT, unseen, "unowned", 1);
        recorder.close(tick, true, now);
        Report report = recorder.result();
        if (report.memoryCutoff() != null) throw new AssertionError("unexpected memory cutoff details");
        Window window = report.windows().get(0);
        if (!window.partial()) throw new AssertionError("partial window lost");
        checkTotal(window, 27);
        check(window, "direct", 4, b, null);
        check(window, "addressChild", 2, null, a);
        check(window, "ownerChild", 3, null, b);
        check(window, "resumed", 5, null, a);
        check(window, "crossWorld", 6, otherWorld, a);
        for (String operation : List.of("acrossBoundary", "worldTick")) {
            Work child = window.work().stream().filter(w -> operation.equals(w.operation())).findFirst().orElseThrow();
            if (child.nanos() != MS || !"unknown".equals(child.granularity()) || child.point() == null
                    || !WORLD_CONTEXT.equals(child.point().kind()) || !"two".equals(child.point().dimension())
                    || child.callerPoint() != null) throw new AssertionError("incorrect inherited dimension: " + child);
        }
        check(window, "chunk", 1, chunk, null);
        check(window, "overlap", 1, overlap, null);
        check(window, "outsideChild", 1, null, null);
        check(window, "unowned", 1, null, null);
    }

    private void historicalEndpoint() {
        Object handler = new Object();
        recorder.observe(handler, now);
        for (Point caller : List.of(a, c)) {
            long tick = open(SERVER_TICK, null, null);
            long actor = open(RECEIVER, caller, null);
            for (int i = 0; i < 40; i++) interval(ENDPOINT_ARGUMENT, handler, "shared", 1);
            recorder.close(actor, false, now);
            recorder.close(tick, false, now);
        }
        List<Window> windows = recorder.result().windows();
        for (int i = 0; i < 2; i++) {
            Window window = windows.get(i);
            checkTotal(window, 40);
            check(window, "shared", 40, null, i == 0 ? a : c);
            if (window.work().size() > 4) throw new AssertionError("retained a row per invocation");
        }
    }

    private void tasks() {
        Object wrapped = new Object(), raw = new Object(), unrelated = new Object();
        long tick = open(SERVER_TICK, null, null);
        long actor = open(RECEIVER, a, null);
        long neighbor = open(LEVEL_BLOCK_OPERATION, b, "neighbor");
        recorder.admit(wrapped, true, now);
        recorder.close(neighbor, false, now);
        recorder.admit(raw, false, now);
        // Pumping an unrelated task while A is active must not lend it A's coordinates.
        long nestedTask = open(TASK, unrelated, null);
        interval(ENDPOINT_ARGUMENT, unseen, "differentTask", 1);
        recorder.close(nestedTask, false, now);
        recorder.close(actor, false, now);
        recorder.close(tick, false, now);
        for (Object item : List.of(raw, wrapped, wrapped)) {
            long task = open(TASK, item, null);
            interval(ENDPOINT_ARGUMENT, unseen, "queued", 2);
            recorder.close(task, false, now);
        }
        List<Window> windows = recorder.result().windows();
        check(windows.get(0), "differentTask", 1, null, null);
        for (int i = 1; i <= 3; i++) {
            if (!windows.get(i).betweenTicks()) throw new AssertionError("missing between-tick window");
            checkTotal(windows.get(i), 2);
            var origins = windows.get(i).origins();
            if (!origins.equals(i == 2 ? List.of(new Origin(a, 1)) : List.of()))
                throw new AssertionError("incorrect enqueue site " + origins);
            check(windows.get(i), "queued", 2, null, i == 2 ? a : null);
        }
    }

    private void nestedTasks() {
        // Equal Runnable instances exercise reference identity for the queue and the doRunTask bridge.
        record Item(int id) implements Runnable { @Override public void run() {} }
        Item outer = new Item(1), nested = new Item(1), raw = new Item(1);
        long tick = open(SERVER_TICK, null, null);
        long actor = open(RECEIVER, a, null);
        recorder.admit(outer, true, now);
        recorder.close(actor, false, now);
        actor = open(RECEIVER, b, null);
        recorder.admit(nested, true, now);
        recorder.close(actor, false, now);
        recorder.close(tick, false, now);
        long task = open(TASK, outer, null);
        if (recorder.open(TASK, server, outer, null, null, now) != 0)
            throw new AssertionError("super call counted as a second scheduling occurrence");
        interval(ENDPOINT_ARGUMENT, unseen, "outerBefore", 2);
        long inner = open(TASK, nested, null);
        interval(ENDPOINT_ARGUMENT, unseen, "inner", 3);
        recorder.close(inner, true, now);
        inner = open(TASK, raw, null);
        interval(ENDPOINT_ARGUMENT, unseen, "unobserved", 4);
        recorder.close(inner, false, now);
        interval(ENDPOINT_ARGUMENT, unseen, "outerAfter", 5);
        recorder.close(task, false, now);
        Window window = recorder.result().windows().get(1);
        checkTotal(window, 14);
        check(window, "outerBefore", 2, null, a);
        check(window, "inner", 3, null, b);
        check(window, "unobserved", 4, null, null);
        check(window, "outerAfter", 5, null, a);
        if (!window.origins().equals(List.of(new Origin(a, 1), new Origin(b, 1))))
            throw new AssertionError("unexpected nested scheduling origins " + window.origins());
    }

    private void memoryCutoff() {
        open(SERVER_TICK, null, null);
        open(RECEIVER, a, null);
        interval(ENDPOINT_ARGUMENT, unseen, "admitted", 4);
        long rejected = recorder.open(ENDPOINT_ARGUMENT, server, unseen, null, "overBudget", now);
        Report report = recorder.result();
        Window window = report.windows().get(0);
        if (rejected != 0 || !"memory".equals(report.cutoff()) || !window.partial())
            throw new AssertionError("source keys did not respect the capture budget");
        if (!new MemoryCutoff(3 * 768, 768, 3 * 768).equals(report.memoryCutoff()))
            throw new AssertionError("wrong counters for rejected work key: " + report.memoryCutoff());
        check(window, "admitted", 4, null, a);
        checkTotal(window, 4);
    }

    private static void check(Window window, String operation, int millis, Point target, Point caller) {
        List<Work> rows = window.work().stream().filter(w -> operation.equals(w.operation())).toList();
        if (rows.size() != 1 || rows.get(0).nanos() != millis * MS
                || !Objects.equals(target, rows.get(0).point()) || !Objects.equals(caller, rows.get(0).callerPoint()))
            throw new AssertionError(operation + ": " + rows);
    }

    private static void checkTotal(Window window, int millis) {
        if (window.elapsedNanos() != millis * MS || window.work().stream().mapToLong(Work::nanos).sum() != millis * MS)
            throw new AssertionError("exclusive total: " + window);
    }
}
