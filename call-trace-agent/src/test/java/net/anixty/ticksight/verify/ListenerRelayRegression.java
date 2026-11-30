package net.anixty.ticksight.verify;

import fixture.relay.RelayFixture;
import fixture.relay.event.tick.Pulse;
import net.anixty.ticksight.agent.LocationRecorder;
import net.anixty.ticksight.agent.PreparedAgent;
import java.lang.reflect.InvocationTargetException;

public final class ListenerRelayRegression {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static final class Outer implements Runnable { public void run() {} }

    public static void main(String[] args) throws Throwable {
        boolean all = args.length != 0 && args[0].equals("all");
        var a = new RelayFixture.Located();
        var b = new RelayFixture.Nested();
        var bad = new RelayFixture.Failing();
        var service = new RelayFixture.ServiceOnly();
        var unrelated = new RelayFixture.UnrelatedOnly();
        var pulse = new Pulse();
        Object server = new net.minecraft.server.MinecraftServer();
        var outer = new Outer();
        int[] calls = {0};
        var bridge = new LocationRecorder.Bridge() {
            public boolean isServer(Object value) { return value == server; }
            public LocationRecorder.Point locate(int kind, Object receiver, Object first, Object second, Object world) { return null; }
            public boolean mayBeReceiver(Object object) { return object == a || object == b; }
            public LocationRecorder.Point receiver(Object object) {
                calls[0]++;
                if (!mayBeReceiver(object)) return null;
                return new LocationRecorder.Point("test", object == a ? 1 : 2, 70, 9, "block_entity", "fixture", null, null, true);
            }
            public void tickStarted(int n, long millis, long nanos) {}
            public void tickEnded() {}
        };
        var recorder = new LocationRecorder(bridge, 5_000_000_000L, 32L << 20, 0);
        var prepared = new PreparedAgent(all, true, 32L << 20);
        var fanout = RelayFixture.fanout(true, a, b);
        var reflect = RelayFixture.fanout(false, a, b);
        var failing = RelayFixture.fanout(true, a, bad);
        var reflectiveFailure = RelayFixture.fanout(false, bad);
        var unwrapped = RelayFixture.guarded(false, new RelayFixture.UnwrappedOnly(), a, b);
        var unwrapFailure = RelayFixture.guarded(false, a, bad);
        var audited = RelayFixture.guarded(true, unrelated);
        prepared.install(server.getClass(), null);
        recorder.use(prepared);
        var session = PreparedAgent.class.getDeclaredField("session");
        session.setAccessible(true);
        var generation = session.get(prepared).getClass().getDeclaredField("generation");
        generation.setAccessible(true);
        long id = generation.getLong(session.get(prepared));
        var dispatch = LocationRecorder.class.getDeclaredMethod("dispatch", long.class, Object.class, Object.class, String.class);
        dispatch.setAccessible(true);
        try {
            RelayFixture.select(fanout, a); check(RelayFixture.fire(pulse) == RelayFixture.VALUE, "prepared idle return");
            check(calls[0] == 0, "idle called the bridge");
            recorder.activate();
            long task = LocationRecorder.enter(id, LocationRecorder.TASK, server, null, null);
            long subscriber = (Long)dispatch.invoke(null, id, outer, null, "run");
            check(task != 0 && subscriber != 0, "outer task");
            RelayFixture.select(a, null); check(RelayFixture.fire(pulse) == RelayFixture.VALUE, "single listener");
            for (var multi : new RelayFixture.Listener[]{fanout, reflect, unwrapped}) {
                RelayFixture.select(multi, a); check(RelayFixture.fire(pulse) == RelayFixture.VALUE, "multi/nested return");
            }
            RelayFixture.select(failing, a);
            try { RelayFixture.fire(pulse); throw new AssertionError("missing exception"); }
            catch (RuntimeException error) { check(error == RelayFixture.ERROR, "changed exception identity"); }
            RelayFixture.select(reflectiveFailure, a);
            try { RelayFixture.fire(pulse); throw new AssertionError("missing wrapped exception"); }
            catch (java.lang.reflect.UndeclaredThrowableException error) { throw new AssertionError("unexpected proxy wrapper",error); }
            catch (InvocationTargetException error) { check(error.getCause() == RelayFixture.ERROR, "changed Method.invoke semantics"); }
            RelayFixture.select(unwrapFailure, a);
            try { RelayFixture.fire(pulse); throw new AssertionError("missing unwrapped exception"); }
            catch (RuntimeException error) { check(error == RelayFixture.ERROR, "changed unwrapped cause"); }
            RelayFixture.select(audited, null);
            check(RelayFixture.fire(pulse) == RelayFixture.VALUE, "guard with unrelated work");
            RelayFixture.select(RelayFixture.guarded(true, bad), null);
            try { RelayFixture.fire(pulse); throw new AssertionError("missing audited exception"); }
            catch (RuntimeException error) { check(error == RelayFixture.ERROR && RelayFixture.audits == 1, "changed audited guard"); }
            RelayFixture.select(service, null);
            check(RelayFixture.service(pulse) == RelayFixture.VALUE, "service return");
            check(RelayFixture.unrelated(unrelated, pulse) == RelayFixture.VALUE, "unrelated return");
            LocationRecorder.exit(id, subscriber, false); LocationRecorder.exit(id, task, false);
            recorder.freeze(); prepared.finishCapture();
            var report = recorder.result();check(report.cutoff() == null && report.windows().size() == 1, "incomplete capture");
            var window = report.windows().get(0); long sum = 0;
            boolean first = false, second = false, opaque = false, sawUnwrapped = false;
            for (var row : window.work()) {
                sum += row.nanos(); var handler = row.handler();
                if (handler == null) continue;
                check(!handler.name().contains("ServiceOnly#") && !handler.name().contains("UnrelatedOnly#"),
                        "a service or unanchored reflective helper acquired a listener identity: " + handler);
                if (handler.dispatchRoot() == null) continue;
                check(handler.dispatchRoot().contains("Outer#run"), "wrong root "+handler);
                if (handler.name().contains("UnwrappedOnly#notify")) sawUnwrapped = true;
                if (handler.name().contains("Located#notify")) {
                    check(row.point() != null && row.point().x() == 1, "A wrong coordinates"); first = true;
                } else if (handler.name().contains("Nested#notify")) {
                    check(row.point() != null && row.point().x() == 2, "B wrong coordinates"); second = true;
                } else if (handler.name().contains("Failing#notify")) {
                    check(row.point() == null && row.callerPoint() == null, "leaked caller"); opaque = true;
                }
            }
            check(first && second && opaque && sawUnwrapped, "missing measured listener "+window.work());
            check(sum == window.elapsedNanos(), "listener intervals counted twice or dropped");
            int before = calls[0]; RelayFixture.select(fanout, a); RelayFixture.fire(pulse);
            check(calls[0] == before, "bridge was active after freeze");
            System.out.println("PASS verified relay bytecode: single, two proxy layouts, nested targets, opaque listener, exact returns and exceptions, exclusive wall time; all="+all);
        } finally { recorder.freeze(); prepared.restore(); }
    }
}
