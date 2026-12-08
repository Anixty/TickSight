package net.anixty.ticksight.agent;

import java.util.List;

import static net.anixty.ticksight.agent.LocationRecorder.*;

/** The same concrete endpoint can move, disappear, or serve several sites during a capture. */
final class LocationBindingRegression {
    private static final Point BE = new Point("one", 2, 4, 6, "block_entity", "device", null, null, true);
    private static final Point OTHER = new Point("two", 8, 10, 12, "block_entity", "moved", null, null, true);
    // The event's dimension is outside the selection. Its callback may act on a selected target in another world.
    private static final Point WORLD_POINT = new Point("one", null, null, null, "world", "level", null, null, false);

    private static final class Endpoint {
        Point current;
        @Override public boolean equals(Object other) { return other instanceof Endpoint; }
        @Override public int hashCode() { return 1; }
    }

    private record Wrapper(Endpoint inventory) {}

    private static final Bridge BRIDGE = new Bridge() {
        public boolean isServer(Object value) { return true; }
        public Point receiver(Object value) { return value instanceof Endpoint e ? e.current : null; }
        public Point storageTarget(Object value) { return value instanceof Wrapper w ? receiver(w.inventory()) : null; }
        public Point locate(int kind, Object receiver, Object first, Object second, Object world) {
            return kind == WORLD_EVENT ? WORLD_POINT : null;
        }
        public void tickStarted(int n, long millis, long nanos) {}
        public void tickEnded() {}
    };

    static void run() {
        currentStorage();
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        var first = new Endpoint();
        var second = new Endpoint();
        recorder.observe(first, 0);
        recorder.observe(second, 0);
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        long level = recorder.open(LEVEL_POST, null, null, null, null, 0);
        long outer = recorder.open(RECEIVER, first, null, null, "first", 0);
        first.current = BE;
        long located = recorder.open(RECEIVER, first, null, null, "located", 2);
        long nested = recorder.open(RECEIVER, second, null, null, "nested", 5);
        recorder.close(nested, true, 9);
        recorder.close(located, false, 10);
        first.current = OTHER;
        long moved = recorder.open(RECEIVER, first, null, null, "moved", 10);
        recorder.close(moved, false, 12);
        first.current = null;
        long removed = recorder.open(RECEIVER, first, null, null, "removed", 12);
        recorder.close(removed, false, 13);
        recorder.close(outer, false, 14);
        recorder.close(level, false, 14);
        recorder.close(tick, false, 14);
        Window window = recorder.result().windows().get(0);
        var rows = window.work();
        int id = row(rows, "first").logicalOwner().id();
        Work child = row(rows, "nested");
        if (row(rows, "first").nanos() != 3 || !unknownTargetInEvent(row(rows, "first"))
                || !BE.equals(row(rows, "located").point()) || row(rows, "located").nanos() != 4
                || !OTHER.equals(row(rows, "moved").point()) || row(rows, "moved").nanos() != 2
                || !unknownTargetInEvent(row(rows, "removed")) || row(rows, "removed").callerPoint() != null
                || child.logicalOwner().id() == id || child.nanos() != 4 || child.point() != null
                || !BE.equals(child.callerPoint()) || rows.stream().mapToLong(Work::nanos).sum() != 14)
            throw new AssertionError("receiver identity or exclusive intervals: " + rows);
        for (String operation : List.of("located", "moved", "removed"))
            if (row(rows, operation).logicalOwner().id() != id) throw new AssertionError("split identity");
        overflow();
    }

    private static void currentStorage() {
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        var inventory = new Endpoint();
        var endpoint = new Wrapper(inventory);
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        inventory.current = BE;
        long operation = recorder.open(STORAGE_ARGUMENT, null, endpoint, null, "insert", 0);
        long child = recorder.open(ENDPOINT_ARGUMENT, null, new Object(), null, "opaque", 2);
        recorder.close(child, false, 5);
        recorder.close(operation, false, 6);
        inventory.current = OTHER;
        recorder.close(recorder.open(STORAGE_WRAPPER, endpoint, null, null, "extract", 6), false, 9);
        inventory.current = null;
        recorder.close(recorder.open(STORAGE_ARGUMENT, null, endpoint, null, "detached", 9), false, 11);
        recorder.close(tick, false, 11);
        var rows = recorder.result().windows().get(0).work();
        if (!BE.equals(row(rows, "insert").point()) || row(rows, "insert").nanos() != 3
                || !OTHER.equals(row(rows, "extract").point()) || row(rows, "opaque").callerPoint() != null
                || row(rows, "opaque").point() != null || row(rows, "detached").point() != null
                || rows.stream().mapToLong(Work::nanos).sum() != 11)
            throw new AssertionError("storage target became caller, went stale or duplicated time " + rows);
    }

    private static boolean unknownTargetInEvent(Work row) {
        return "unknown".equals(row.granularity()) && row.point() != null && row.point().included()
                && WORLD_CONTEXT.equals(row.point().kind()) && "one".equals(row.point().dimension()) && row.point().x() == null;
    }

    private static Work row(List<Work> rows, String operation) {
        return rows.stream().filter(w -> operation.equals(w.operation())).findFirst().orElseThrow();
    }

    private static void overflow() {
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        long level = recorder.open(LEVEL_POST, null, null, null, null, 0);
        var parent = new Endpoint();
        recorder.observe(parent, 0);
        long outer = recorder.open(RECEIVER, parent, null, null, "outer", 0);
        for (int i = 0; i < 4096; i++) {
            var endpoint = new Endpoint();
            recorder.observe(endpoint, i);
            long token = recorder.open(RECEIVER, endpoint, null, null, "nested", i);
            recorder.close(token, false, i + 1);
        }
        recorder.close(outer, false, 4096);
        recorder.close(level, false, 4096);
        recorder.close(tick, false, 4096);
        var report = recorder.result();
        var rows = report.windows().get(0).work();
        if (!report.logicalOwnerOverflow() || report.cutoff() != null
                || row(rows, "outer").nanos() != 0
                || rows.stream().filter(w -> w.logicalOwner() == null).mapToLong(Work::nanos).sum() != 1
                || rows.stream().mapToLong(Work::nanos).sum() != 4096)
            throw new AssertionError("overflow nested under a known owner lost or misattributed time");
    }
}
