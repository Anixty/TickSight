package net.anixty.ticksight.agent;

import java.util.List;
import java.util.Map;

import static net.anixty.ticksight.agent.LocationRecorder.*;

final class ServiceGroupRegression {
    // Two manager objects may compare equal while dispatching completely different work.
    private record Manager(String name) {}
    private static final Object SERVICE = new Object();
    private static final Bridge BRIDGE = new Bridge() {
        public boolean isServer(Object receiver) { return true; }
        public Point receiver(Object receiver) { return receiver instanceof Point p ? p : null; }
        public Point locate(int kind, Object receiver, Object first, Object second, Object world) {
            return first instanceof Point p ? p : null;
        }
        public void tickStarted(int number, long millis, long nanos) {}
        public void tickEnded() {}
    };

    private static Point point(int x, String kind, boolean included) {
        return new Point("world", x, 64, 0, kind, "fixture", null, null, included);
    }

    private static long group(LocationRecorder recorder, Object manager, String operation, long now) {
        return recorder.open(SERVICE_GROUP, manager, SERVICE, null, operation, now);
    }

    private static void visit(LocationRecorder recorder, Point point, long start, long end) {
        long device = recorder.open(RECEIVER, point, null, null, "device", start);
        if (device == 0) throw new AssertionError("missing device frame");
        recorder.close(device, false, end);
    }

    static void run() {
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        var first = new Manager("same");
        var second = new Manager("same");
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        long outer = group(recorder, first, "scan", 1);
        visit(recorder, point(1, "block_entity", true), 3, 8);
        visit(recorder, point(1, "block_entity", true), 8, 9);
        long query = recorder.open(LEVEL_BLOCK_OPERATION, null, point(5, "block_operation", true), null, "query", 9);
        recorder.close(query, false, 10);
        long inner = group(recorder, second, "scan", 10);
        visit(recorder, point(2, "block_entity", true), 11, 13);
        visit(recorder, point(3, "block_entity", false), 13, 15);
        recorder.close(inner, true, 16);
        long task = recorder.open(TASK, null, new Object(), null, null, 16);
        visit(recorder, point(4, "block_entity", true), 16, 18);
        recorder.close(task, false, 18);
        recorder.close(outer, false, 21);
        long maintenance = group(recorder, first, "maintenance", 22);
        visit(recorder, point(6, "block_entity", true), 23, 24);
        recorder.close(maintenance, false, 27);
        recorder.close(tick, false, 30);
        tick = recorder.open(SERVER_TICK, null, null, null, null, 40);
        recorder.close(group(recorder, first, "scan", 41), false, 45);
        recorder.close(tick, false, 46);

        Report report = recorder.result();
        List<Work> rows = report.windows().get(0).work();
        var subtotal = new java.util.HashMap<ServiceGroup,Long>();
        for (Work row : rows) if (row.serviceGroup() != null) subtotal.merge(row.serviceGroup(), row.nanos(), Long::sum);
        String type = Manager.class.getName(), service = Object.class.getName();
        var a = new ServiceGroup(1, type, 1, service, "scan");
        var b = new ServiceGroup(2, type, 1, service, "scan");
        var other = new ServiceGroup(1, type, 1, service, "maintenance");
        if (!subtotal.equals(Map.of(a, 12L, b, 6L, other, 5L)) || rows.stream().mapToLong(Work::nanos).sum() != 30
                || rows.stream().filter(w -> a.equals(w.serviceGroup()) && w.point() == null).mapToLong(Work::nanos).sum() != 5
                || rows.stream().filter(w -> b.equals(w.serviceGroup()) && "outside".equals(w.granularity())).mapToLong(Work::nanos).sum() != 2
                || report.windows().get(1).work().stream().filter(w -> a.equals(w.serviceGroup())).mapToLong(Work::nanos).sum() != 4)
            throw new AssertionError("service groups changed exclusive work: " + subtotal);
        if (!report.serviceAnchors().equals(Map.of(
                1, new ServiceAnchors(List.of(new ServiceAnchor("world", 1, 64, 0), new ServiceAnchor("world", 6, 64, 0)), false),
                2, new ServiceAnchors(List.of(new ServiceAnchor("world", 2, 64, 0)), false))) || report.serviceGroupOverflow())
            throw new AssertionError("unexpected anchors " + report.serviceAnchors());
        limits();
        registeredRecipients();
    }

    private static void registeredRecipients() {
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        var manager = new Manager("example");
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        long callback = group(recorder, manager, "scan", 0);
        Point north = new Point("world", 1, 64, 0, FACE_SLOT_HOST, "fixture:bus", null, null, true,
                new LookupDetail(null, "north", null, null, null, "fixture.Reader", "fixture:reader"));
        Point south = new Point("world", 1, 64, 0, FACE_SLOT_HOST, "fixture:bus", null, null, true,
                new LookupDetail(null, "south", null, null, null, "fixture.Writer", null));
        var registered = new Object();
        var unresolved = new Object();
        int[] reads = {0};
        LocationRecorder.SubscriberReader reader = (service, generation, limit) -> {
            reads[0]++;
            return new SubscriberRegistry.Snapshot(List.of(
                    new SubscriberRegistry.Recipient(registered, north), new SubscriberRegistry.Recipient(registered, north),
                    new SubscriberRegistry.Recipient(new Object(), north), new SubscriberRegistry.Recipient(south, null),
                    new SubscriberRegistry.Recipient(unresolved, null),
                    new SubscriberRegistry.Recipient(point(2, "block_entity", false), north)), true);
        };
        recorder.captureSubscribers(new Object(), 1, reader);
        long task = recorder.open(TASK, null, new Object(), null, null, 1);
        recorder.captureSubscribers(SERVICE, 1, reader);
        recorder.close(task, false, 1);
        recorder.captureSubscribers(SERVICE, 1, reader);
        recorder.captureSubscribers(SERVICE, 2, reader);
        // A completely separate observed work location is not a registered subscriber.
        visit(recorder, point(70, "block_entity", true), 3, 5);
        recorder.close(callback, false, 6);
        recorder.captureSubscribers(SERVICE, 7, reader);
        recorder.close(tick, false, 8);
        var report = recorder.result();
        var key = new ServiceGroup(1, Manager.class.getName(), 1, Object.class.getName(), "scan");
        var anchor = new ServiceAnchor("world", 1, 64, 0);
        var expected = new ServiceSubscribers(5, List.of(new ServiceSubscriber(anchor, "fixture:reader", "north", 2),
                new ServiceSubscriber(anchor, "fixture.Writer", "south", 1)), true);
        if (reads[0] != 1 || !report.serviceSubscribers().equals(Map.of(key, expected))
                || !report.serviceAnchors().get(1).points().equals(List.of(new ServiceAnchor("world", 70, 64, 0))))
            throw new AssertionError("subscriber evidence leaked or timed coordinates were changed: " + report);

        var ambiguous = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        tick = ambiguous.open(SERVER_TICK, null, null, null, null, 0);
        callback = group(ambiguous, manager, "scan", 0);
        ambiguous.captureSubscribers(SERVICE, 1, reader);
        ambiguous.close(callback, false, 1);
        var otherService = new Object();
        callback = ambiguous.open(SERVICE_GROUP, manager, otherService, null, "scan", 1);
        ambiguous.captureSubscribers(otherService, 2, (value, generation, limit) ->
                new SubscriberRegistry.Snapshot(List.of(), true));
        ambiguous.close(callback, false, 3);
        ambiguous.close(tick, false, 3);
        var secondKey = new ServiceGroup(1, Manager.class.getName(), 2, Object.class.getName(), "scan");
        if (reads[0] != 2 || !ambiguous.result().serviceSubscribers().equals(Map.of(
                key, expected, secondKey, new ServiceSubscribers(0, List.of(), true))))
            throw new AssertionError("two service instances of one class shared a subscriber list");
    }

    private static void limits() {
        var recorder = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 32L << 20, 0);
        long tick = recorder.open(SERVER_TICK, null, null, null, null, 0);
        long outer = group(recorder, new Object(), "scan", 1);
        for (int i = 0; i < 80; i++) visit(recorder, point(i, "block_entity", true), 1, 1);
        for (int i = 1; i < 4096; i++) recorder.close(group(recorder, new Object(), "scan", 1), false, 1);
        recorder.close(group(recorder, new Object(), "skipped", 1), false, 3);
        recorder.close(outer, false, 3);
        recorder.close(tick, false, 4);
        var report = recorder.result();
        ServiceAnchors anchors = report.serviceAnchors().get(1);
        if (!report.serviceGroupOverflow() || !anchors.truncated() || anchors.points().size() != 64
                || report.windows().get(0).work().stream().filter(w -> w.serviceGroup() != null).mapToLong(Work::nanos).sum() != 0)
            throw new AssertionError("overflow leaked to an enclosing group");

        var limited = new LocationRecorder(BRIDGE, Long.MAX_VALUE, 1024, 0);
        limited.open(SERVER_TICK, null, null, null, null, 0);
        if (group(limited, new Object(), "over budget", 10) != 0) throw new AssertionError("exceeded capture budget");
        var stopped = limited.result();
        if (!"memory".equals(stopped.cutoff()) || !stopped.windows().get(0).partial()
                || stopped.windows().get(0).elapsedNanos() != 10)
            throw new AssertionError("group creation lost the partial window");
    }
}
