package net.anixty.ticksight.verify;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.ToIntFunction;
import net.anixty.ticksight.agent.AgentWork;
import net.anixty.ticksight.agent.PreparedAgent;

/** A real server-tick method is present, but cannot run until startup returns. */
final class StartupPreparationProof {
    static void run(Instrumentation jvm, boolean calls, boolean locations, Object server, Class<?> target,
                    ToIntFunction<byte[]> sites) throws Exception {
        Class<?> anchor = server.getClass();
        var tick = anchor.getMethod("method_3748", BooleanSupplier.class);
        var boundaries = new AtomicInteger();
        var schedule = new AtomicReference<AgentWork>();
        var work = new AgentWork(10_000_000L, (stage, status, done, total) -> {}, instance -> {
            if (instance != server) throw new AssertionError("Unexpected server boundary");
            boundaries.incrementAndGet();
            schedule.get().tickWithoutDebt();
        }, () -> 8, true, null, () -> new Class<?>[0], 4);
        schedule.set(work);
        if (locations && !calls) verifyStartupRollback(jvm, anchor, target, sites);
        var prepared = new PreparedAgent(calls, locations, 32L << 20);
        var observer = new ClassFileTransformer() {
            volatile int targetSites = -1;
            volatile int serverSites = -1;
            volatile boolean restoring;
            final CountDownLatch change = new CountDownLatch(1);

            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) {
                if (type == target) targetSites = sites.applyAsInt(bytes);
                if (type == anchor) serverSites = sites.applyAsInt(bytes);
                if (type != null && restoring) change.countDown();
                return null;
            }
        };
        // No call to any tick/grant API during installation.
        start(() -> prepared.installAtStartup(anchor, work)).get(20, TimeUnit.SECONDS);
        if (boundaries.get() != 0) throw new AssertionError("A tick ran before startup completed");
        jvm.addTransformer(observer, true);
        try {
            jvm.retransformClasses(target, anchor);
            if (observer.targetSites <= 0 || observer.serverSites <= 0)
                throw new AssertionError("Startup returned before instrumentation was installed");
            observer.restoring = true;
            var restore = start(prepared::restore);
            if (observer.change.await(150, TimeUnit.MILLISECONDS) || restore.isDone())
                throw new AssertionError("Live restore reused the unpaced startup policy");

            // Only executing the instrumented fixture tick may now issue a grant.
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!restore.isDone() && System.nanoTime() < end) {
                tick.invoke(server, (BooleanSupplier) () -> true);
                Thread.sleep(2);
            }
            restore.get(1, TimeUnit.SECONDS);
            if (boundaries.get() < 1 || observer.change.getCount() != 0
                    || observer.targetSites != 0 || observer.serverSites != 0)
                throw new AssertionError("Live restore failed to remove the startup and tick-completion hooks");
        } finally {
            jvm.removeTransformer(observer);
            work.shutdown();
        }
        System.out.println("Verified startup instrumentation without tick grants and live restoration on fixture server ticks.");
    }

    private static void verifyStartupRollback(Instrumentation jvm, Class<?> anchor, Class<?> target,
                                              ToIntFunction<byte[]> sites) throws Exception {
        var work = new AgentWork(10_000_000L, (s, status, done, total) -> {}, receiver -> {
            throw new AssertionError("A tick ran during startup rollback");
        }, () -> 1, true, null, () -> new Class<?>[0], 1);
        var interrupted = new PreparedAgent(false, true, 32L << 20);
        var stop = new ClassFileTransformer() {
            boolean sawServer;
            volatile boolean requested;
            volatile boolean rolledBack;

            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) {
                if (type == anchor) {
                    sawServer = true;
                    if (requested && sites.applyAsInt(bytes) == 0) rolledBack = true;
                } else if (sawServer && type == target && !requested) {
                    requested = true;
                    interrupted.cancelInstall();
                }
                return null;
            }
        };
        jvm.addTransformer(stop, true);
        try {
            try {
                start(() -> interrupted.installAtStartup(anchor, work)).get(20, TimeUnit.SECONDS);
                throw new AssertionError("Cancelled startup unexpectedly succeeded");
            } catch (ExecutionException error) {
                if (!(error.getCause() instanceof CancellationException) || error.getCause().getSuppressed().length != 0)
                    throw error;
            }
            if (!stop.requested || !stop.rolledBack)
                throw new AssertionError("Startup cancellation did not restore the server boundary before its first tick");
        } finally {
            jvm.removeTransformer(stop);
            work.shutdown();
        }
    }

    private static FutureTask<Void> start(Runnable action) throws InterruptedException {
        var started = new CountDownLatch(1);
        var task = new FutureTask<Void>(() -> { started.countDown(); action.run(); return null; });
        var thread = new Thread(task, "TickSight startup preparation proof");
        thread.setDaemon(true);
        thread.start();
        if (!started.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test worker failed to start");
        return task;
    }
}
