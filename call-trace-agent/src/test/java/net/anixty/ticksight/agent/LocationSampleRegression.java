package net.anixty.ticksight.agent;

import static net.anixty.ticksight.agent.LocationRecorder.*;

/** A sampled stack may be published only to the same uninterrupted location measurement. */
final class LocationSampleRegression {
    static void run() {
        Bridge bridge = new Bridge() {
            public Point locate(int kind, Object receiver, Object first, Object second, Object world) {
                return first instanceof Point p ? p : null;
            }
            public Point receiver(Object receiver) { return null; }
            public boolean isServer(Object receiver) { return true; }
            public void tickStarted(int n, long millis, long nanos) {}
            public void tickEnded() {}
        };
        var r = new LocationRecorder(bridge, Long.MAX_VALUE, 32L << 20, 0);
        r.activate();
        try {
            long g = LocationRecorder.activeGeneration();
            long tick = enter(g, SERVER_TICK, null, null, null);
            if (tick == 0 || r.sampleCursor() != null) throw new AssertionError("unplaced root acquired a sample row");
            var a = new Point("one", 1, 2, 3, "block_operation", "first", null, null, true);
            var b = new Point("one", 7, 8, 9, "block_operation", "second", null, null, true);
            long outer = enter(g, LEVEL_BLOCK_OPERATION, null, a, null);
            var first = r.sampleCursor();
            if (first == null || r.confirmSample(first) == null) throw new AssertionError("stable target");
            long nested = enter(g, LEVEL_BLOCK_OPERATION, null, b, null);
            var second = r.sampleCursor();
            if (second == null || r.confirmSample(first) != null) throw new AssertionError("sample crossed into different target");
            exit(g, nested, false);
            if (r.confirmSample(first) != null || r.confirmSample(second) != null) throw new AssertionError("nested pop reassigned a stack");
            Object row = r.confirmSample(r.sampleCursor());
            exit(g, outer, false);
            exit(g, tick, false);
            r.freeze();
            if (r.confirmSample(first) != null) throw new AssertionError("closed capture retained sample");
            Window w = r.result().windows().get(0);
            for (int i = 0; i < w.work().size(); i++) if (row != null && sampleKey(w, i) == row && a.equals(w.work().get(i).point())) return;
            throw new AssertionError("stable sample does not identify its report row");
        } finally { r.freeze(); }
    }

    private LocationSampleRegression() {}
}
