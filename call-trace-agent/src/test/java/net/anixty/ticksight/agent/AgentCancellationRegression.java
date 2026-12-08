package net.anixty.ticksight.agent;

import fixture.ticksight.ShutdownTarget;
import fixture.ticksight.PrepareTargets;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** JDK-only cancellation and rollback regression for the tick hook install path. */
public final class AgentCancellationRegression {
    public static final class SyntheticMinecraftServer {
        public void tickServer(java.util.function.BooleanSupplier shouldKeepTicking) {
            if (shouldKeepTicking.getAsBoolean()) { }
        }
    }

    interface InstrumentationProbe {
        void invoke(Class<?>[] types, boolean restoring, Transform transform) throws Exception;
    }

    interface Transform {
        void run() throws Exception;
    }

    record Fixture(Instrumentation instrumentation, AtomicInteger retransforms,
                           AtomicInteger changedCallbacks, CountDownLatch entered,
                           CountDownLatch release, AtomicInteger holdCall, AtomicInteger registrations,
                           AtomicReference<Class<?>[]> loaded,
                           CopyOnWriteArrayList<ClassFileTransformer> transformers,
                           AtomicReference<InstrumentationProbe> probe) { }
    static final AtomicReference<Fixture> ACTIVE = new AtomicReference<>();
    private static final Instrumentation PROXY = makeProxy();

    public static void main(String[] args) throws Exception {
        AgentSession.initialize(PROXY);
        if (args.length == 1) {
            if (args[0].equals("parallel-exit")) AgentPrepareConcurrencyRegression.exitDuringParallelInstall();
            else shutdownCase(args[0]);
            return;
        }
        freshSafePostBootstrapsDespiteHistoricalDebt();
        unsafeAndStalePostsStayGated();
        ordinaryBulkDoesNotUseBootstrapGrant();
        budgetChangesOnRealGrants();
        liveRestoreWaitsForTicks();
        cancelledStartupRollsBackWithoutTicks();
        pauseDuringParallelInstallKeepsItsQueue();
        cancellationBeforeMutationDoesNotRetransform();
        cancellationDuringMutationRestoresHook();
        liveWorldStopAllowsAnotherPreparation();
        AgentPrepareConcurrencyRegression.run();
        LocationBindingRegression.run();
        ServiceGroupRegression.run();
        EntityDispatchRegression.run();
        ServiceDispatchRegression.run();
        SubscriberRegression.run();
        SubscriberSafetyRegression.run();
        SidedStateRegression.run();
        FaceSlotHostRegression.run();
        RegistryPortRegression.run();
        PositionedNodeRegression.run();
        FreshTransferRegression.run();
        OwnedFaceMemberRegression.run();
        LocationCallerRegression.run();
        LocationSampleRegression.run();
        PositionedNodeItemsRegression.run();
        SchemaFailureCacheRegression.main(new String[0]);
        for (String test : new String[]{"before-registration", "bootstrap-wait", "bootstrap-in-flight",
                "bulk-in-flight", "prepared", "restore-wait", "restore-in-flight", "late-in-flight",
                "restore-joining-late", "parallel-exit"}) {
            runShutdownFork(test);
        }
        System.out.println("Agent cancellation regressions passed");
    }

    // The process shutdown signal must never be reset in a living JVM.
    private static void runShutdownFork(String test) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process fork = new ProcessBuilder(java, "-Xverify:all", "-Xmx96m", "-classpath",
                System.getProperty("java.class.path"), AgentCancellationRegression.class.getName(), test)
                .inheritIO().start();
        try {
            require(fork.waitFor(20, TimeUnit.SECONDS), "shutdown fork timed out: " + test);
            require(fork.exitValue() == 0, "shutdown fork failed: " + test);
        } finally {
            if (fork.isAlive()) fork.destroyForcibly();
        }
    }

    private static void shutdownCase(String test) throws Exception {
        require(CallRecorder.apiVersion() == 30, "wrong Locations bridge ABI");
        Fixture f = fixture(false);
        ACTIVE.set(f);
        f.loaded().set(new Class<?>[]{SyntheticMinecraftServer.class, ShutdownTarget.class});
        AgentSession session = new AgentSession(true, false, 1_048_576);
        AgentWork work = work();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable install = () -> AgentSession.install(session, SyntheticMinecraftServer.class, work);
        Thread operation = null;
        switch (test) {
            case "before-registration" -> { }
            case "bootstrap-wait" -> {
                operation = worker(install, failure);
                awaitWaiting(operation);
                require(f.retransforms().get() == 0, "install bypassed bootstrap wait");
            }
            case "bootstrap-in-flight", "bulk-in-flight" -> {
                f.holdCall().set(test.equals("bootstrap-in-flight") ? 1 : 2);
                operation = worker(install, failure);
                tickUntilBlocked(f, session, work);
            }
            case "prepared", "restore-wait", "restore-in-flight", "late-in-flight", "restore-joining-late" -> {
                Thread preparing = worker(install, failure);
                driveTicks(preparing, session, work);
                require(failure.get() == null, "prepare failed: " + failure.get());
                require(f.retransforms().get() == 2 && f.changedCallbacks().get() == 2,
                        "fixture did not install boundary and caller bytecode");
                if (test.equals("restore-wait")) {
                    operation = worker(() -> AgentSession.restore(session), failure);
                    awaitWaiting(operation);
                    require(f.retransforms().get() == 2, "ungranted restoration called Instrumentation");
                }
                if (test.equals("restore-in-flight")) {
                    f.holdCall().set(3);
                    operation = worker(() -> AgentSession.restore(session), failure);
                    tickUntilBlocked(f, session, work);
                }
                if (test.equals("late-in-flight") || test.equals("restore-joining-late")) {
                    f.holdCall().set(3);
                    Class<?> late = ShutdownTarget.Late.class;
                    f.loaded().set(new Class<?>[]{SyntheticMinecraftServer.class, ShutdownTarget.class, late});
                    for (ClassFileTransformer transformer : f.transformers())
                        transformer.transform(late.getModule(), late.getClassLoader(), late.getName().replace('.', '/'),
                                null, null, originalBytes(late));
                    session.recordingWindow(true);
                    require(f.entered().await(5, TimeUnit.SECONDS), "late definition never reached JVM");
                    if (test.equals("restore-joining-late")) {
                        operation = worker(() -> AgentSession.restore(session), failure);
                        awaitLateJoin(operation);
                    }
                }
            }
            default -> throw new AssertionError("unknown fixture " + test);
        }

        int calls = f.retransforms().get();
        int registrations = f.registrations().get();
        AtomicReference<Throwable> exitFailure = new AtomicReference<>();
        Thread shutdown = worker(CallRecorder::beginJvmShutdown, exitFailure);
        try {
            shutdown.join(2_000);
            require(!shutdown.isAlive(), "exit signal waited for native operation: " + test);
            require(exitFailure.get() == null, "exit signal failed: " + exitFailure.get());
            if (test.equals("late-in-flight")) {
                Thread cleanup = worker(() -> AgentSession.restore(session), failure);
                cleanup.join(2_000);
                require(!cleanup.isAlive(), "process exit joined blocked late loader");
            }
            if (test.equals("restore-joining-late")) {
                operation.join(2_000);
                require(!operation.isAlive(), "already restoring still waits for blocked late loader on process exit");
            }
        } finally {
            f.release().countDown();
        }
        if (operation != null) {
            operation.join(2_000);
            require(!operation.isAlive(), "exit did not wake transition without another server tick: " + test);
        }
        require(failure.get() == null || failure.get() instanceof CancellationException,
                "transition failed without normal cancellation: " + failure.get());

        CallRecorder.beginJvmShutdown();
        AgentSession.restore(session);
        try { AgentSession.install(new AgentSession(true, false, 1_048_576), SyntheticMinecraftServer.class, null); }
        catch (IllegalStateException expected) { }
        require(f.registrations().get() == registrations, "new transformer was registered after process exit: " + test);
        require(f.retransforms().get() == calls, "native retransformation started after process exit: " + test);
        System.out.println("Process exit regression passed: " + test);
    }

    private static Thread worker(Runnable action, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try { action.run(); }
            catch (Throwable thrown) { failure.compareAndSet(null, thrown); }
        }, "ticksight-shutdown-regression");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void liveWorldStopAllowsAnotherPreparation() throws Exception {
        for (int world = 1; world <= 2; world++) {
            Fixture f = fixture(false);
            f.loaded().set(new Class<?>[]{SyntheticMinecraftServer.class, ShutdownTarget.class});
            ACTIVE.set(f);
            AgentSession session = new AgentSession(true, false, 1_048_576);
            AgentWork work = work();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            driveTicks(worker(() -> AgentSession.install(session, SyntheticMinecraftServer.class, work), failure),
                    session, work);
            require(failure.get() == null && f.changedCallbacks().get() == 2,
                    "live world did not prepare: " + world + " " + failure.get());
            // A closed world's ticks stop, but the host JVM remains available.
            work.shutdown();
            Thread restore = worker(() -> AgentSession.restore(session), failure);
            restore.join(2_000);
            require(!restore.isAlive() && failure.get() == null, "living JVM did not finish world restoration");
            require(f.retransforms().get() == 4 && f.transformers().isEmpty(),
                    "living JVM did not restore both physical hooks before the next world");
        }
    }

    private static void tickUntilBlocked(Fixture f, AgentSession session, AgentWork work) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!f.entered().await(2, TimeUnit.MILLISECONDS) && System.nanoTime() < deadline) tick(session, work);
        require(f.entered().getCount() == 0, "fixture did not enter targeted retransformation");
    }

    private static void driveTicks(Thread worker, AgentSession session, AgentWork work) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.isAlive() && System.nanoTime() < deadline) {
            tick(session, work);
            worker.join(2);
        }
        require(!worker.isAlive(), "fixture transition did not finish with live ticks");
    }

    private static void tick(AgentSession session, AgentWork work) {
        work.startBoundaryTick();
        TickCompletion.completed(new SyntheticMinecraftServer(), session.generation);
        work.tick(1_000_000_000L, 100_000_000L, 10_000_000L, 2_000_000_000L, System.nanoTime());
    }

    private static void freshSafePostBootstrapsDespiteHistoricalDebt() {
        AgentWork work = work();
        require(work.startBoundaryTick(), "safe post could not start");
        work.tick(1_000_000_000L, 100_000_000L, 10_000_000L, 2_000_000_000L, System.nanoTime());
        AgentWork.Stage stage = work.new Stage("fixture", 1);
        long started = stage.beforeBoundary(() -> false);
        stage.after(started, 1, true);
        work.shutdown();
    }

    private static void unsafeAndStalePostsStayGated() throws Exception {
        AgentWork noPost = work();
        require(noPost.startBoundaryTick(), "unconfirmed fixture tick could not start");
        noPost.tick(1_000_000_000L, 100_000_000L);
        assertBoundaryWaits(noPost, "unconfirmed POST opened the bootstrap gate");

        AgentWork longTick = work();
        require(longTick.startBoundaryTick(), "long tick fixture could not start");
        longTick.tick(1_000_000_000L, 100_000_000L, 150_000_000L, 2_000_000_000L, System.nanoTime());
        assertBoundaryWaits(longTick, "long tick opened the bootstrap gate");

        AgentWork stale = work();
        require(stale.startBoundaryTick(), "stale post fixture could not start");
        stale.tick(1_000_000_000L, 100_000_000L, 10_000_000L, 2_000_000_000L,
                System.nanoTime() - TimeUnit.SECONDS.toNanos(1));
        assertBoundaryWaits(stale, "stale POST opened the bootstrap gate");

        AgentWork resetOptOut = new AgentWork(5_000_000L, (a, b, c, d) -> { }, null);
        resetOptOut.tick(1_000_000_000L, 100_000_000L);
        assertBoundaryWaits(resetOptOut, "reset opt-out opened the bootstrap gate");
    }

    private static void ordinaryBulkDoesNotUseBootstrapGrant() throws Exception {
        AgentWork work = work();
        require(work.startBoundaryTick(), "bulk fixture tick could not start");
        work.tick(1_000_000_000L, 100_000_000L, 10_000_000L, 2_000_000_000L, System.nanoTime());
        AgentWork.Stage stage = work.new Stage("bulk", 2);
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        Thread bulk = new Thread(() -> {
            entered.countDown();
            try { stage.before(false, cancelled::get); }
            catch (java.util.concurrent.CancellationException expected) { }
        }, "ticksight-bulk-gate");
        bulk.start();
        require(entered.await(1, TimeUnit.SECONDS), "bulk fixture did not start");
        Thread.sleep(50);
        require(bulk.isAlive(), "normal bulk consumed the hook bootstrap grant");
        cancelled.set(true);
        work.wake();
        bulk.join(2_000);
        require(!bulk.isAlive(), "bulk gate did not respond to cancellation");
        work.shutdown();
    }

    private static void assertBoundaryWaits(AgentWork work, String failure) throws Exception {
        AgentWork.Stage stage = work.new Stage("gate", 1);
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            entered.countDown();
            try { stage.beforeBoundary(cancelled::get); }
            catch (java.util.concurrent.CancellationException expected) { }
        }, "ticksight-boundary-gate");
        waiter.start();
        require(entered.await(1, TimeUnit.SECONDS), "boundary fixture did not start");
        Thread.sleep(50);
        require(waiter.isAlive(), failure);
        cancelled.set(true);
        work.wake();
        waiter.join(2_000);
        require(!waiter.isAlive(), "boundary gate did not respond to cancellation");
        work.shutdown();
    }

    private static void budgetChangesOnRealGrants() throws Exception {
        final long initial = 10_000_000L, increased = 300_000_000L, decreased = 5_000_000L;
        AtomicLong configured = new AtomicLong(initial);
        var work = new AgentWork(configured::get, (a, b, c, d) -> {}, null, () -> 64,
                false, null, () -> new Class<?>[0], 1);
        var stage = work.new Stage("restore", 8);
        require(work.budgetNanos() == initial, "wrong initial live budget");
        work.tickWithoutDebt();
        stage.before(true, () -> false);
        configured.set(increased);
        require(work.budgetNanos() == initial, "an in-flight grant changed size");
        stage.after(System.nanoTime() - initial * 2, 1, true);

        var failure = new AtomicReference<Throwable>();
        Thread blocked = worker(() -> stage.before(true, () -> false), failure);
        try {
            awaitWaiting(blocked);
            work.tickWithoutDebt();
            blocked.join(2_000);
            require(!blocked.isAlive() && failure.get() == null && work.budgetNanos() == increased,
                    "next boundary tick did not use the increased budget");
            configured.set(decreased);
            work.tick(0, Long.MAX_VALUE);
            require(work.budgetNanos() == decreased, "ordinary tick did not use the decreased budget");
        } finally {
            work.shutdown();
        }
    }

    private static void liveRestoreWaitsForTicks() throws Exception {
        AgentWork work = work();
        AgentWork withUnusedGrant = work();
        withUnusedGrant.tickWithoutDebt();
        var restore = work.new Stage("restore", 8);
        var failure = new AtomicReference<Throwable>();
        var released = new CountDownLatch(1);
        Thread blocked = worker(() -> {
            restore.before(true, () -> false);
            released.countDown();
        }, failure);
        try {
            awaitWaiting(blocked);
            require(!released.await(2250, TimeUnit.MILLISECONDS),
                    "restoration ran without a tick grant on a live stalled server");
            var staleStage = withUnusedGrant.new Stage("restore", 1);
            Thread stale = worker(() -> staleStage.before(true, () -> false), failure);
            awaitWaiting(stale);
            work.tickWithoutDebt();
            withUnusedGrant.tickWithoutDebt();
            blocked.join(2_000);
            stale.join(2_000);
            require(!blocked.isAlive() && !stale.isAlive() && failure.get() == null && released.getCount() == 0,
                    "resuming server ticks did not release waiting restoration");
        } finally {
            work.shutdown();
            withUnusedGrant.shutdown();
        }
    }

    private static void cancelledStartupRollsBackWithoutTicks() throws Exception {
        var fixture = fixture(false);
        ACTIVE.set(fixture);
        fixture.loaded().set(PrepareTargets.rampClasses());
        var prepared = new PreparedAgent(true, false, 1L << 20);
        var work = new AgentWork(1L, (stage, status, done, total) -> {}, null, () -> 8);
        var rejected = new AtomicBoolean();
        var stopping = new AtomicBoolean();
        var installed = new CopyOnWriteArrayList<Class<?>>();
        var restored = new CopyOnWriteArrayList<Class<?>>();
        fixture.probe().set((types, restoring, transform) -> {
            require(types.length <= 8, "startup exceeded configured class limit");
            if (!restoring && types.length == 8 && rejected.compareAndSet(false, true))
                throw new java.lang.instrument.UnmodifiableClassException("rejected startup fixture batch");
            transform.run();
            (restoring ? restored : installed).addAll(java.util.List.of(types));
            if (!restoring && installed.size() >= 8) stopping.set(true);
        });
        var failure = new AtomicReference<Throwable>();
        Thread install = worker(() -> prepared.installAtStartup(null, work, stopping::get), failure);
        install.join(5_000);
        require(!install.isAlive(), "startup cancellation waited for nonexistent ticks");
        require(failure.get() instanceof CancellationException, "unexpected startup outcome: " + failure.get());
        require(rejected.get() && installed.size() == 8, "startup did not split the rejected full batch");
        require(restored.size() == installed.size() && restored.containsAll(installed)
                && fixture.transformers().isEmpty(), "startup rollback left a transformed class");
        System.out.println("Startup bisects rejected batches and rolls back a cancelled install without any tick grants");
    }

    private static void pauseDuringParallelInstallKeepsItsQueue() throws Exception {
        var f = fixture(true);
        var targets = java.util.List.of(PrepareTargets.rampClasses());
        f.loaded().set(targets.toArray(Class<?>[]::new));
        ACTIVE.set(f);
        var installed = new CopyOnWriteArrayList<Class<?>>();
        var restored = new CopyOnWriteArrayList<Class<?>>();
        f.probe().set((types, restoring, transform) -> {
            transform.run();
            (restoring ? restored : installed).addAll(java.util.List.of(types));
        });
        var work = new AgentWork(500_000_000L, (a, b, c, d) -> {}, null, () -> 8, false, null,
                () -> new Class<?>[0], 4);
        var session = new AgentSession(true, false, 1_048_576);
        var failure = new AtomicReference<Throwable>();
        Thread install = worker(() -> AgentSession.install(session, null, work), failure);
        try {
            awaitWaiting(install);
            work.tickWithoutDebt();
            require(f.entered().await(2, TimeUnit.SECONDS), "no in-flight preparation to stop");
            work.pause();
            require(work.isPauseRequested() && !work.isPaused(), "pause acknowledged an in-flight call");
            f.release().countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!work.isPaused() && install.isAlive() && System.nanoTime() < until) Thread.sleep(1);
            require(work.isPaused() && !f.transformers().isEmpty(), "pause rolled back preparation or did not drain");
            int previous = f.retransforms().get();
            for (int i = 0; i < 12; i++) work.tickWithoutDebt();
            require(f.retransforms().get() == previous && restored.isEmpty(), "paused ticks ran native work");
            work.resume();
            install.join(40);
            require(install.isAlive() && f.retransforms().get() == previous, "resuming banked a tick grant");
            pumpGrantedTicks(install, work);
            require(failure.get() == null && installed.size() == targets.size() && installed.containsAll(targets),
                    "resuming preparation lost or repeated an input: " + failure.get());
            pumpGrantedTicks(worker(() -> AgentSession.restore(session), failure), work);
            require(failure.get() == null && restored.size() == targets.size() && restored.containsAll(targets),
                    "resumed preparation lost physical rollback membership: " + failure.get());
        } finally {
            f.release().countDown();
            work.shutdown();
        }
    }

    private static void pumpGrantedTicks(Thread worker, AgentWork work) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.isAlive() && System.nanoTime() < until) {
            work.tickWithoutDebt();
            worker.join(3);
        }
        require(!worker.isAlive(), "transition did not finish on live grants");
    }

    private static void cancellationBeforeMutationDoesNotRetransform() throws Exception {
        Fixture f = fixture(false);
        ACTIVE.set(f);
        AgentSession session = new AgentSession(false, false, 1_048_576);
        AgentWork work = work();
        Thread install = new Thread(() -> {
            try { AgentSession.install(session, SyntheticMinecraftServer.class, work); }
            catch (RuntimeException expected) { }
        }, "ticksight-cancel-before-hook");
        install.start();
        awaitWaiting(install);
        session.cancelInstall();
        install.join(5_000);
        require(!install.isAlive(), "pre-mutation cancellation did not finish");
        require(f.retransforms().get() == 0, "pre-mutation cancellation entered retransformation");
        require(f.changedCallbacks().get() == 0, "pre-mutation cancellation changed the hook");
        work.shutdown();
    }

    private static void cancellationDuringMutationRestoresHook() throws Exception {
        Fixture f = fixture(true);
        ACTIVE.set(f);
        AgentSession session = new AgentSession(false, false, 1_048_576);
        AgentWork work = work();
        Thread install = new Thread(() -> {
            try { AgentSession.install(session, SyntheticMinecraftServer.class, work); }
            catch (RuntimeException expected) { }
        }, "ticksight-cancel-in-flight");
        install.start();
        require(work.startBoundaryTick(), "could not start synthetic fresh tick");
        work.tick(1_000_000_000L, 100_000_000L, 10_000_000L, 2_000_000_000L, System.nanoTime());
        require(f.entered().await(5, TimeUnit.SECONDS), "install never entered retransformation");
        session.cancelInstall();
        f.release().countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (install.isAlive() && System.nanoTime() < deadline) {
            tick(session, work);
            Thread.sleep(2);
        }
        install.join(5_000);
        require(!install.isAlive(), "in-flight cancellation did not roll back");
        require(f.changedCallbacks().get() >= 1, "fixture did not observe a changed hook");
        require(f.retransforms().get() >= 2, "changed hook was not retransformed during cleanup");
        work.shutdown();
    }

    private static AgentWork work() {
        AgentWork[] holder = new AgentWork[1];
        holder[0] = new AgentWork(5_000_000L, (stage, status, processed, total) -> { },
                server -> holder[0].tickWithoutDebt());
        return holder[0];
    }

    static Fixture fixture(boolean holdFirst) {
        AtomicInteger retransforms = new AtomicInteger();
        AtomicInteger changed = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var transformers = new CopyOnWriteArrayList<ClassFileTransformer>();
        return new Fixture(PROXY, retransforms, changed, entered, release, new AtomicInteger(holdFirst ? 1 : 0),
                new AtomicInteger(), new AtomicReference<>(new Class<?>[]{SyntheticMinecraftServer.class}), transformers,
                new AtomicReference<>());
    }

    private static byte[] originalBytes(Class<?> type) throws java.io.IOException {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (var in = type.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing synthetic class bytes");
            return in.readAllBytes();
        }
    }

    private static Instrumentation makeProxy() {
        return (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(), new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    Fixture f = ACTIVE.get();
                    if (f == null) throw new IllegalStateException("no active fake instrumentation fixture");
                    return switch (method.getName()) {
                        case "isRetransformClassesSupported" -> true;
                        case "getAllLoadedClasses" -> f.loaded().get();
                        case "isModifiableClass" -> true;
                        case "addTransformer" -> {
                            f.registrations().incrementAndGet();
                            f.transformers().add((ClassFileTransformer) args[0]);
                            yield null;
                        }
                        case "removeTransformer" -> f.transformers().remove(args[0]);
                        case "retransformClasses" -> {
                            int call = f.retransforms().incrementAndGet();
                            if (f.holdCall().compareAndSet(call, 0)) {
                                f.entered().countDown();
                                if (!f.release().await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test latch timed out");
                            }
                            Class<?>[] types = (Class<?>[]) args[0];
                            InstrumentationProbe probe = f.probe().get();
                            if (probe == null) transform(f, types);
                            else probe.invoke(types, f.transformers().isEmpty(), () -> transform(f, types));
                            yield null;
                        }
                        case "toString" -> "FakeInstrumentation";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException("Unexpected Instrumentation call: " + method);
                    };
                });
    }

    private static void transform(Fixture fixture, Class<?>[] types) throws Exception {
        for (Class<?> type : types) {
            byte[] bytes = originalBytes(type);
            for (ClassFileTransformer transformer : fixture.transformers()) {
                byte[] output = transformer.transform(type.getModule(), type.getClassLoader(),
                        type.getName().replace('.', '/'), type, (ProtectionDomain) null, bytes);
                if (output != null) { bytes = output; fixture.changedCallbacks().incrementAndGet(); }
            }
        }
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.WAITING || thread.getState() == Thread.State.TIMED_WAITING) return;
            Thread.sleep(1);
        }
        throw new AssertionError("transition did not reach a waiting state before cancellation");
    }

    private static void awaitLateJoin(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().equals(Thread.class.getName()) && frame.getMethodName().equals("join")) return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("manual restore did not reach the late worker join");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
