package net.anixty.ticksight.verify;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import net.anixty.ticksight.agent.AgentWork;
import net.anixty.ticksight.agent.CallRecorder;
import net.anixty.ticksight.agent.LocationRecorder;
import net.anixty.ticksight.agent.PreparedAgent;

/** Verify delayed classes with the current and the legacy recorder entry points. */
@SuppressWarnings("deprecation")
final class RetainedCaptureProof {
    private static final long SECOND = 1_000_000_000L, MEMORY = 32L << 20;

    static void run(Instrumentation jvm, PreparedAgent prepared, AgentWork schedule, boolean calls, boolean locations,
                    Object server, Object level, Object capability, Method lookup, Object handlerEndpoint,
                    Function<String, Class<?>> define,
                    ToIntFunction<byte[]> sites) throws Exception {
        var writes = new ConcurrentHashMap<Class<?>, Integer>();
        var observer = new ClassFileTransformer() {
            volatile boolean simulateExpensiveNativeCall;
            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) {
                if (type != null && type.getClassLoader() == server.getClass().getClassLoader()) {
                    // An accidental install would consume more than the entire 10 ms receiver budget.
                    if (simulateExpensiveNativeCall) {
                        long deadline = System.nanoTime() + 20_000_000L;
                        for (long remaining; (remaining = deadline - System.nanoTime()) > 0;)
                            LockSupport.parkNanos(remaining);
                    }
                    writes.put(type, sites.applyAsInt(bytes));
                }
                return null;
            }
        };
        jvm.addTransformer(observer, true);
        try {
            jvm.retransformClasses(handlerEndpoint.getClass());
            int originalSites = writes.getOrDefault(handlerEndpoint.getClass(), 0);
            if (originalSites == 0) throw new AssertionError("Missing prior handler hook");
            writes.clear();
            Object first = define.apply("IdleEndpoint").getConstructor().newInstance();
            if (!prepared.hasPendingDefinitions()) throw new AssertionError("Late idle definition lost");
            Object second;
            if (locations) {
                var bridge = new EndpointBridge(server);
                var normal = new LocationRecorder(bridge, 2 * SECOND, MEMORY, 0);
                normal.use(prepared);
                observer.simulateExpensiveNativeCall = true;
                normal.activate();
                second = define.apply("InsideEndpoint").getConstructor().newInstance();
                for (int i = 0; i < 12; i++) {
                    tick(server, () -> {
                        exercise(first, level, capability, lookup); exercise(second, level, capability, lookup);
                        exercise(handlerEndpoint, level, capability, lookup);
                    });
                }
                normal.freeze();
                prepared.finishCapture();
                observer.simulateExpensiveNativeCall = false;
                var report = normal.result();
                if (report.cutoff() != null || report.uninstrumentedReceiverTypes() == 0 ||
                        report.windows().stream().filter(w -> !w.betweenTicks() && !w.partial()).count() != 12 ||
                        !writes.isEmpty() || !normal.lateClasses().deferred() || !prepared.hasPendingDefinitions())
                    throw new AssertionError("12-tick capture must finish without native work and report missing receiver coverage");
                System.out.println("Verified 12 full Locations ticks at 10 ms with unseen receivers: zero native calls, missing coverage reported.");
                var limited = new LocationRecorder(bridge, 2 * SECOND, MEMORY, 0);
                limited.use(prepared, true); limited.activate();
                tick(server, () -> exercise(handlerEndpoint, level, capability, lookup));
                assertExternalUpdate(jvm, writes, second.getClass(), handlerEndpoint.getClass(), originalSites);
                bridge.forceCutoff = true;
                tick(server, () -> {});
                limited.freeze();
                prepared.finishCapture();
                if (!"heap".equals(limited.cutoff())) throw new AssertionError("Expected Locations heap cutoff");
            } else {
                var limited = calls(prepared, true);
                limited.beginServerTick(1);
                if (!limited.beginTarget(1, 1)) throw new AssertionError("Existing prepared target missing");
                second = define.apply("InsideEndpoint").getConstructor().newInstance();
                exercise(first, level, capability, lookup); exercise(second, level, capability, lookup);
                if (!limited.lateClasses().deferred()) throw new AssertionError("Capture started a late class installer");
                limited.endTarget(); limited.endServerTick();
                assertExternalUpdate(jvm, writes, second.getClass(), handlerEndpoint.getClass(), originalSites);
                long retained = limited.reservedBytes();
                limited.beginServerTick(new CallRecorder.Limits(SECOND, -1, 2 * SECOND, retained - 1, 0));
                limited.freeze();
                prepared.finishCapture();
                if (!"memory".equals(limited.stopInformation().reason())) throw new AssertionError("Expected Calls memory cutoff");
            }
            if (!writes.isEmpty() || !prepared.hasPendingDefinitions())
                throw new AssertionError("Existing-only capture retransformed classes or consumed the pending queue: " + writes);

            LiveRestoreBudgetProof.withTickGrants(schedule, () -> prepared.refreshPending(() -> false));
            if (writes.getOrDefault(first.getClass(), 0) <= 0 || writes.getOrDefault(second.getClass(), 0) <= 0
                    || writes.containsKey(server.getClass()))
                throw new AssertionError("Incremental refresh missed a new class or rewrote the existing server: " + writes);
            if (locations && !calls && writes.getOrDefault(handlerEndpoint.getClass(), 0) <= originalSites)
                throw new AssertionError("Deferred receiver role missing from existing handler");
            writes.clear();
            if (locations) {
                var healthy = new LocationRecorder(new EndpointBridge(server), 2 * SECOND, MEMORY, 0);
                healthy.use(prepared, false); healthy.activate();
                tick(server, () -> { exercise(first, level, capability, lookup); exercise(second, level, capability, lookup); });
                healthy.freeze(); prepared.finishCapture();
                var report = healthy.result();
                if (report.cutoff() != null || report.windows().stream().filter(w -> !w.betweenTicks() && !w.partial()).count() != 1
                        || report.windows().stream().flatMap(w -> w.work().stream()).noneMatch(w -> w.point() != null
                                && "capability lookup".equals(w.operation()))
                        || report.windows().stream().flatMap(w -> w.work().stream()).filter(w -> w.logicalOwner() != null
                                && w.point() == null).map(w -> w.logicalOwner().id()).distinct().count() != 2)
                    throw new AssertionError("Late endpoints did not retain both identities and the timed lookup target after cutoff");
            }
            if (calls) {
                var healthy = calls(prepared, false);
                healthy.beginServerTick(1);
                if (!healthy.beginTarget(2, 1)) throw new AssertionError("Failed to start fresh Calls capture");
                exercise(first, level, capability, lookup); exercise(second, level, capability, lookup);
                healthy.endTarget(); healthy.endServerTick(); healthy.freeze(); prepared.finishCapture();
                var report = healthy.result();
                if (healthy.hasExceededLimit() || !report.targets().keySet().equals(java.util.Set.of(2)))
                    throw new AssertionError("Calls data or cutoff leaked from prior capture");
                for (Object endpoint : List.of(first, second))
                    if (report.methods().stream().noneMatch(m -> m.className().equals(endpoint.getClass().getName())
                            && m.name().equals("getEnergyStored")))
                        throw new AssertionError("Late Calls method absent: " + endpoint.getClass());
            }
            if (!writes.isEmpty()) throw new AssertionError("Reusing installed classes caused retransformation: " + writes);
            System.out.println("Verified existing-only capture, preserved pending classes and incremental capture after cutoff.");
        } finally { jvm.removeTransformer(observer); }
    }

    private static void assertExternalUpdate(Instrumentation jvm, ConcurrentHashMap<Class<?>, Integer> writes,
                                             Class<?> pending, Class<?> existing, int originalSites) throws Exception {
        if (!writes.isEmpty()) throw new AssertionError("Capture initiated native work: " + writes);
        jvm.retransformClasses(pending, existing); // Simulate another agent asking the VM to retransform both.
        if (!Integer.valueOf(0).equals(writes.get(pending)) || !Integer.valueOf(originalSites).equals(writes.get(existing)))
            throw new AssertionError("External retransform introduced hooks or lost prior hooks: " + writes);
        writes.clear();
    }

    private static CallRecorder calls(PreparedAgent prepared, boolean allowNew) {
        var recorder = new CallRecorder(SECOND, -1, 2 * SECOND, MEMORY, 0);
        recorder.use(prepared, allowNew); recorder.activate();
        return recorder;
    }

    private static void tick(Object server, Runnable action) throws Exception {
        server.getClass().getMethod("method_3748", BooleanSupplier.class)
                .invoke(server, (BooleanSupplier) () -> { action.run(); return true; });
    }

    private static void exercise(Object endpoint, Object level, Object capability, Method lookup) {
        try {
            if (lookup.invoke(capability, level, endpoint) != endpoint
                    || !Integer.valueOf(37).equals(endpoint.getClass().getMethod("getEnergyStored").invoke(endpoint)))
                throw new AssertionError("Endpoint behavior changed");
        } catch (ReflectiveOperationException failed) { throw new AssertionError(failed); }
    }

    private static final class EndpointBridge implements LocationRecorder.Bridge {
        final Object server;
        boolean forceCutoff;
        EndpointBridge(Object server) { this.server = server; }
        public boolean isServer(Object candidate) { return server == candidate; }
        public LocationRecorder.Point locate(int kind, Object receiver, Object first, Object second, Object world) {
            return kind == LocationRecorder.CAPABILITY
                    ? new LocationRecorder.Point("world", 12, 64, 3, "block", "endpoint", null, null, true) : null;
        }
        public LocationRecorder.Point receiver(Object object) { return null; }
        public LocationRecorder.Limits windowLimits(LocationRecorder.Limits current) {
            return forceCutoff ? new LocationRecorder.Limits(2 * SECOND, MEMORY, Long.MAX_VALUE) : current;
        }
        public void tickStarted(int number, long millis, long nanos) {}
        public void tickEnded() {}
    }
}
