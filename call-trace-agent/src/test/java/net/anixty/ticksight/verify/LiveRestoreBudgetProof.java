package net.anixty.ticksight.verify;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToIntFunction;
import net.anixty.ticksight.agent.AgentWork;
import net.anixty.ticksight.agent.PreparedAgent;

/** Observe real JVM callbacks across a deliberate pause in server tick grants. */
final class LiveRestoreBudgetProof {
    static void run(Instrumentation jvm, Class<?> server, Class<?> target, ToIntFunction<byte[]> sites) throws Exception {
        var nanos = new AtomicLong(TimeUnit.MILLISECONDS.toNanos(10));
        var work = new AgentWork(nanos::get, (a, b, c, d) -> {}, null, () -> 1, false, null,
                () -> new Class<?>[0], 1);
        var prepared = new PreparedAgent(false, true, 32L << 20);
        var failure = new AtomicReference<Throwable>();
        pump(work, worker(() -> prepared.install(server, work), failure), failure);

        var callback = new CountDownLatch(1);
        var observer = new ClassFileTransformer() {
            volatile boolean restoring;
            volatile int installedSites = -1;
            volatile int restoredSites = -1;

            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) {
                if (restoring && type != null) callback.countDown();
                if (type == target) {
                    if (restoring) restoredSites = sites.applyAsInt(bytes);
                    else installedSites = sites.applyAsInt(bytes);
                }
                return null;
            }
        };
        jvm.addTransformer(observer, true);
        try {
            jvm.retransformClasses(target);
            if (observer.installedSites <= 0) throw new AssertionError("Test target has no location hooks");
            observer.restoring = true;
            nanos.set(TimeUnit.MILLISECONDS.toNanos(50));
            Thread restore = worker(prepared::restore, failure);
            awaitTickGate(restore, failure);
            if (callback.await(2300, TimeUnit.MILLISECONDS))
                throw new AssertionError("Native retransformation occurred during a stalled tick");
            if (work.budgetNanos() != TimeUnit.MILLISECONDS.toNanos(10))
                throw new AssertionError("Configuration update itself granted budget");
            work.pause();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!work.isPaused() && restore.isAlive() && System.nanoTime() < until) Thread.sleep(1);
            if (!work.isPaused()) throw new AssertionError("Restore worker did not acknowledge pause");
            for (int i = 0; i < 16; i++) {
                work.tickWithoutDebt();
                if (callback.await(5, TimeUnit.MILLISECONDS)) throw new AssertionError("Paused restore entered the JVM");
            }
            work.resume();
            if (callback.await(50, TimeUnit.MILLISECONDS)) throw new AssertionError("Resume reused a paused tick grant");
            pump(work, restore, failure);
            if (work.budgetNanos() != nanos.get() || callback.getCount() != 0 || observer.restoredSites != 0)
                throw new AssertionError("Real restoration failed to resume with new budget and clean target bytes");
            System.out.println("Verified live Locations restore: no JVM retransforms without ticks for 2300 ms or on 16 paused ticks; "
                    + "10 -> 50 ms applied on next grant; target hooks physically removed.");
        } finally {
            jvm.removeTransformer(observer);
            work.shutdown();
        }
    }

    private static void awaitTickGate(Thread thread, AtomicReference<Throwable> failure) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < until) {
            for (var frame : thread.getStackTrace())
                if (frame.getClassName().equals(AgentWork.class.getName()) && frame.getMethodName().equals("waitForTick")) return;
            Thread.sleep(1);
        }
        throw new AssertionError("Restoration did not wait for a tick", failure.get());
    }

    private static Thread worker(Runnable action, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try { action.run(); }
            catch (Throwable error) { failure.set(error); }
        }, "TickSight restore budget proof");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    static void withTickGrants(AgentWork work, Runnable action) throws InterruptedException {
        var failure = new AtomicReference<Throwable>();
        pump(work, worker(action, failure), failure);
    }

    private static void pump(AgentWork work, Thread thread, AtomicReference<Throwable> failure) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (thread.isAlive() && System.nanoTime() < until) {
            work.tickWithoutDebt();
            thread.join(2);
        }
        if (thread.isAlive() || failure.get() != null) throw new AssertionError("Agent transition failed", failure.get());
    }
}
