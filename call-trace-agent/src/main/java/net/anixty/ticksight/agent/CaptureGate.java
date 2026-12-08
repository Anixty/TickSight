package net.anixty.ticksight.agent;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.Map;

/** Call sites have constant no-op targets while prepared but idle. */
public final class CaptureGate {
    private record Probe(boolean calls, Class<?> owner, String method, MutableCallSite site) {
        Probe(boolean calls, Class<?> owner, String method, MethodType type) {
            this(calls, owner, method, new MutableCallSite(type));
            disable();
        }

        void disable() {
            MethodType type = site.type();
            site.setTarget(MethodHandles.dropArguments(MethodHandles.zero(type.returnType()), 0, type.parameterList()));
        }

        void enable() {
            try {
                site.setTarget(MethodHandles.lookup().findStatic(owner, method, site.type()));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Could not link TickSight probe " + method, error);
            }
        }
    }

    private static final Map<String, Probe> PROBES = Map.of(
            "subscriberSnapshot", new Probe(false, LocationRecorder.class, "subscriberSnapshot", MethodType.methodType(void.class, long.class, Object.class)),
            "callEnter", new Probe(true, CallRecorder.class, "enter", MethodType.methodType(long.class, long.class, long.class, String.class, String.class, String.class)),
            "callExit", new Probe(true, CallRecorder.class, "exit", MethodType.methodType(void.class, long.class, long.class)),
            "locationEnter", new Probe(false, LocationRecorder.class, "enter",
                    MethodType.methodType(long.class, long.class, int.class, Object.class, Object.class, Object.class)),
            "locationOperation", new Probe(false, LocationRecorder.class, "enterOperation",
                    MethodType.methodType(long.class, long.class, int.class, Object.class, Object.class, Object.class, String.class)),
            "locationLookupEnter", new Probe(false, LocationRecorder.class, "enterLookup",
                    MethodType.methodType(long.class, long.class, int.class, Object.class, Object.class,
                            Object.class, Object.class, Object.class, Object.class)),
            "locationExit", new Probe(false, LocationRecorder.class, "exit",
                    MethodType.methodType(void.class, long.class, long.class, boolean.class)),
            "locationToken", new Probe(false, LocationRecorder.class, "token", MethodType.methodType(long.class, long.class)),
            "locationReturn", new Probe(false, LocationRecorder.class, "returned",
                    MethodType.methodType(void.class, Object.class, long.class, long.class, int.class, Object.class, Object.class, Object.class)),
            "locationLookupReturn", new Probe(false, LocationRecorder.class, "returnedLookup",
                    MethodType.methodType(void.class, Object.class, long.class, long.class, int.class, Object.class,
                            Object.class, Object.class, Object.class, Object.class, Object.class))
    );
    private static final MutableCallSite[] SITES = PROBES.values().stream().map(Probe::site).toArray(MutableCallSite[]::new);
    private static final MethodHandle LOCATION_TOKEN = PROBES.get("locationToken").site.dynamicInvoker();

    private CaptureGate() {}

    static boolean locationActive(long generation) {
        try {
            return (long) LOCATION_TOKEN.invokeExact(generation) != 0;
        } catch (RuntimeException | LinkageError error) {
            return false;
        } catch (Throwable error) {
            throw new AssertionError(error);
        }
    }

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type) {
        Probe probe = PROBES.get(name);
        if (probe == null || !type.equals(probe.site.type())) throw new IllegalArgumentException("Unknown TickSight probe " + name);
        return probe.site;
    }

    /** During preparation only the two lookup return sites collect concrete result classes. */
    static synchronized void warmReceivers(AgentSession session) {
        try {
            MethodHandle observe = MethodHandles.lookup().findVirtual(AgentSession.class, "observeWarmReceiver",
                    MethodType.methodType(void.class, Object.class, long.class, long.class, int.class)).bindTo(session);
            for (String name : new String[]{"locationReturn", "locationLookupReturn"}) {
                MutableCallSite site = PROBES.get(name).site;
                site.setTarget(MethodHandles.dropArguments(observe, 4, site.type().parameterList().subList(4, site.type().parameterCount())));
            }
            MutableCallSite.syncAll(SITES);
        } catch (ReflectiveOperationException failed) {
            throw new IllegalStateException("Could not link TickSight receiver warmup", failed);
        }
    }

    static synchronized void activate(boolean calls) {
        for (Probe probe : PROBES.values()) {
            if (probe.calls == calls) probe.enable();
            else probe.disable();
        }
        MutableCallSite.syncAll(SITES);
    }

    static synchronized void deactivate() {
        for (Probe probe : PROBES.values()) probe.disable();
        MutableCallSite.syncAll(SITES);
    }
}
