package net.anixty.ticksight.agent;

import fixture.ticksight.PrepareTargets;
import java.lang.instrument.UnmodifiableClassException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/** Controls the Instrumentation API boundary independently of HotSpot scheduling. */
final class AgentPrepareConcurrencyRegression {
    private static final long BUDGET = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int CLASS_CAP = 4;

    private record Call(List<Class<?>> classes, int number, CountDownLatch release, boolean parallel) { }

    private static final class Probe implements AgentCancellationRegression.InstrumentationProbe {
        final CopyOnWriteArrayList<Call> entered = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<Integer> completed = new CopyOnWriteArrayList<>();
        final List<Class<?>> applied = Collections.synchronizedList(new ArrayList<>());
        final List<Class<?>> restored = Collections.synchronizedList(new ArrayList<>());
        final AtomicBoolean rejectWide;
        final int blocked;
        final boolean transformBeforeRelease;
        final Set<Class<?>> inFlight = Collections.newSetFromMap(new IdentityHashMap<>());
        int operating;
        int maximumCalls;
        int maximumClasses;
        Call rejected;

        Probe(int blocked, boolean rejectWide, boolean transformBeforeRelease) {
            this.blocked = blocked;
            this.rejectWide = new AtomicBoolean(rejectWide);
            this.transformBeforeRelease = transformBeforeRelease;
        }

        @Override public void invoke(Class<?>[] types, boolean restoring, AgentCancellationRegression.Transform transform)
                throws Exception {
            if (restoring) {
                transform.run();
                restored.addAll(List.of(types));
                return;
            }

            Call call;
            synchronized (this) {
                for (Class<?> type : types) require(inFlight.add(type), "class concurrently retransformed twice: " + type);
                int number = entered.size() + 1;
                call = new Call(List.of(types), number, new CountDownLatch(number <= blocked ? 1 : 0),
                        Thread.currentThread().getName().startsWith("TickSight prepare batch "));
                maximumCalls = Math.max(maximumCalls, ++operating);
                maximumClasses = Math.max(maximumClasses, inFlight.size());
                entered.add(call);
            }
            try {
                if (transformBeforeRelease) transform.run();
                require(call.release().await(5, TimeUnit.SECONDS), "fixture held a JVM call too long");
                if (!transformBeforeRelease) transform.run();
                if (types.length > 1 && rejectWide.compareAndSet(true, false)) {
                    rejected = call;
                    throw new UnmodifiableClassException("deliberate atomic rejection");
                }
                applied.addAll(call.classes());
            } finally {
                synchronized (this) {
                    operating--;
                    inFlight.removeAll(call.classes());
                    completed.add(call.number());
                }
            }
        }

        void unblockAll() { entered.forEach(call -> call.release().countDown()); }
    }

    private static final class TestRun {
        final AgentSession session = new AgentSession(true, false, 1L << 20);
        final AgentWork work;
        final int classCap;
        final Probe probe;
        final AgentCancellationRegression.Fixture fixture = AgentCancellationRegression.fixture(false);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread install;

        TestRun(boolean parallel, int blocked, boolean rejectWide) {
            this(parallel, blocked, rejectWide, false);
        }

        TestRun(boolean parallel, int blocked, boolean rejectWide, boolean transformBeforeRelease) {
            this(parallel ? 2 : 1, CLASS_CAP, blocked, rejectWide, transformBeforeRelease, PrepareTargets.classes());
        }

        TestRun(int threads, int classCap, int blocked, boolean rejectWide, boolean transformBeforeRelease,
                Class<?>[] targets) {
            this(threads, () -> classCap, blocked, rejectWide, transformBeforeRelease, targets);
        }

        TestRun(int threads, IntSupplier classCap, int blocked, boolean rejectWide, boolean transformBeforeRelease,
                Class<?>[] targets) {
            this(threads == 1 ? null : () -> threads, classCap, blocked, rejectWide, transformBeforeRelease, targets);
        }

        TestRun(IntSupplier threads, IntSupplier classCap, int blocked, boolean rejectWide, boolean transformBeforeRelease,
                Class<?>[] targets) {
            this.classCap = classCap.getAsInt();
            probe = new Probe(blocked, rejectWide, transformBeforeRelease);
            fixture.loaded().set(targets);
            fixture.probe().set(probe);
            AgentCancellationRegression.ACTIVE.set(fixture);
            AgentWork.Listener progress = (stage, status, processed, total) -> { };
            work = threads == null
                    ? new AgentWork(BUDGET, progress, null, classCap)
                    : new AgentWork(() -> BUDGET, progress, null, classCap, false, null, () -> new Class<?>[0], threads);
            install = worker(() -> AgentSession.install(session, null, work), failure);
        }

        void initialOverlap() throws InterruptedException {
            initialOverlap(BUDGET);
        }

        void initialOverlap(long allowance) throws InterruptedException {
            awaitTickGate();
            require(probe.entered.isEmpty(), "install entered Instrumentation without a grant");
            if (allowance == BUDGET) work.tickWithoutDebt();
            else work.tick(BUDGET - allowance, BUDGET, 0, Long.MAX_VALUE, 0);
            await(() -> probe.entered.size() >= 2, "one fresh grant did not admit the cold partition");
            Call first = probe.entered.get(0);
            Call second = probe.entered.get(1);
            require(first.classes().size() == 2 && second.classes().size() == 2,
                    "the four-class grant did not partition evenly among two workers");
            require(Collections.disjoint(first.classes(), second.classes()), "concurrent operations share a class");
            require(probe.maximumCalls == 2, "wrong number of simultaneous operations");
            require(probe.maximumClasses <= classCap, "parallel operations exceeded aggregate class ceiling");
        }

        void revokeGrant() { work.tick(TimeUnit.SECONDS.toNanos(1), BUDGET); }

        void awaitTickGate() throws InterruptedException {
            await(this::waitingForGrant, "install did not return to the shared tick gate");
        }

        boolean waitingForGrant() {
            return waitingForGrant(install);
        }

        boolean waitingForGrant(Thread transition) {
            for (StackTraceElement frame : transition.getStackTrace()) {
                if (frame.getClassName().equals(AgentWork.class.getName())
                        && frame.getMethodName().equals("waitForTick")) return true;
            }
            return false;
        }

        void finishInstall() throws InterruptedException {
            probe.unblockAll();
            driveUntilDone(install);
        }

        void restore() throws InterruptedException {
            driveUntilDone(worker(() -> AgentSession.restore(session), failure));
            require(fixture.transformers().isEmpty(), "live restoration left a registered transformer");
            require(equalIdentities(probe.applied, probe.restored), "live restoration lost or repeated a successful class");
        }

        void driveUntilDone(Thread thread) throws InterruptedException {
            driveUntilDone(thread, () -> { });
        }

        void driveUntilDone(Thread thread, Runnable duringTick) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (thread.isAlive() && System.nanoTime() < until) {
                duringTick.run();
                work.tickWithoutDebt();
                thread.join(3);
            }
            require(!thread.isAlive(), "transition did not finish with valid tick grants");
        }
    }

    static void run() throws InterruptedException {
        serialDefault();
        liveWorkerLimit();
        combinedReservationUsesOneQuota();
        staleAndInsufficientGrantsStayGated();
        expensiveSerialCallStillAllowsProbe();
        throughputDecisions();
        firstGrantPartitionsRaggedBatch();
        overlappingWavesGrowToFour();
        overrunDoesNotDispatchAnotherWave();
        waveAcrossTicksChargesEachIntervalOnce();
        overlappingBatchesAndSharedGate();
        isolatedBatchRetry();
        lateQueuePartitionsAndBisects();
        reducedCapDuringWideWave(false);
        reducedCapDuringWideWave(true);
        cancellationDuringOverlap();
    }

    private static void reducedCapDuringWideWave(boolean rejectAfterAdmission) throws InterruptedException {
        var cap = new AtomicInteger(16);
        var admissionChecks = new CountDownLatch(2);
        IntSupplier classCap = () -> {
            if (Thread.currentThread().getName().startsWith("TickSight prepare batch ")) {
                if (!rejectAfterAdmission) cap.set(1);
                admissionChecks.countDown();
            }
            return cap.get();
        };
        List<Class<?>> targets = List.of(PrepareTargets.classes()).subList(0, 8);
        TestRun run = new TestRun(2, classCap, 0, rejectAfterAdmission, false, targets.toArray(Class<?>[]::new));
        var wideCalls = new CountDownLatch(2);
        run.fixture.probe().set((types, restoring, transform) -> {
            if (restoring) require(types.length == 1, "rollback ignored the lowered cap");
            if (!restoring && rejectAfterAdmission && cap.get() == 16) {
                require(types.length == 4, "unexpected original lane width");
                wideCalls.countDown();
                require(wideCalls.await(2, TimeUnit.SECONDS), "wide calls did not overlap");
                cap.set(1);
            }
            run.probe.invoke(types, restoring, transform);
        });
        run.awaitTickGate();
        run.work.tickWithoutDebt();
        require(admissionChecks.await(2, TimeUnit.SECONDS), "both lanes must check the cap on their originating grant");
        run.driveUntilDone(run.install);
        require(run.failure.get() == null, "cap-change dispatch failed: " + run.failure.get());
        run.restore();
        require(run.failure.get() == null, "cap-change rollback failed: " + run.failure.get());
        int admitted = rejectAfterAdmission ? 2 : 0;
        require(run.probe.entered.stream().skip(admitted).allMatch(call -> call.classes().size() == 1),
                "fallback dispatched a batch wider than the new cap");
        require(!rejectAfterAdmission || run.probe.rejected != null && run.probe.rejected.classes().size() == 4,
                "fixture did not reject an admitted wide lane atomically");
        require(equalIdentities(targets, run.probe.applied) && equalIdentities(targets, run.probe.restored),
                "cap change lost or duplicated a class during install or rollback");
    }


    private static void combinedReservationUsesOneQuota() {
        var work = new AgentWork(BUDGET, (stage, status, processed, total) -> { },
                null, () -> CLASS_CAP, false, null, () -> new Class<?>[0], 2);
        AgentWork.Stage stage = work.new Stage("quota", 4);
        work.tickWithoutDebt();
        stage.before(false, () -> false, 4);
        AgentWork.ParallelGrant grant = stage.reserveParallel(4);
        require(grant != null && grant.batches() == 2, "a fresh safe grant did not admit the bounded probe");
        require(grant.cost() > 0 && grant.cost() <= BUDGET, "wave exceeded the shared tick budget");
        // Do not refresh the tick. A partially spent grant must never serve a second cold probe.
        require(stage.reserveParallel(2) == null, "a second probe re-used the same tick budget");
        work.shutdown();
        System.out.println("Preparation reserves a cold wave once from the shared tick budget");
    }

    private static void staleAndInsufficientGrantsStayGated() throws InterruptedException {
        var classCap = new AtomicInteger(CLASS_CAP);
        var work = new AgentWork(BUDGET, (stage, status, processed, total) -> { },
                null, classCap::get, false, null, () -> new Class<?>[0], 2);
        AgentWork.Stage stage = work.new Stage("gating", 4);
        work.tick(BUDGET - TimeUnit.MILLISECONDS.toNanos(125), BUDGET, 0, Long.MAX_VALUE, 0);
        stage.before(false, () -> false, 4);
        require(stage.reserveParallel(4) == null, "an undersized grant admitted an unmeasured wave");

        work.tickWithoutDebt();
        stage.before(false, () -> false, 4);
        Thread.sleep(60);
        require(stage.reserveParallel(4) == null, "a stale heartbeat admitted a parallel wave");

        work.tickWithoutDebt(TimeUnit.SECONDS.toNanos(1), TimeUnit.MILLISECONDS.toNanos(550));
        stage.before(false, () -> false, 4);
        require(stage.reserveParallel(4) == null, "a tick consuming watchdog headroom admitted a parallel wave");

        work.tickWithoutDebt();
        stage.before(false, () -> false, 4);
        AgentWork.ParallelGrant fresh = stage.reserveParallel(4);
        require(fresh != null, "fresh replacement grant did not admit a probe");
        classCap.set(1);
        require(!stage.beginParallel(fresh, () -> false), "an unsent wave ignored the lowered class cap");
        classCap.set(CLASS_CAP);
        work.tick(BUDGET, BUDGET);
        require(!stage.beginParallel(fresh, () -> false), "a worker started with a revoked grant");
        work.shutdown();
        System.out.println("Preparation rejects insufficient or stale grants and revoked worker admission");
    }

    private static void expensiveSerialCallStillAllowsProbe() throws InterruptedException {
        TestRun run = new TestRun(true, 5, false);
        try {
            run.awaitTickGate();
            run.work.tick(BUDGET - TimeUnit.MILLISECONDS.toNanos(200), BUDGET, 0, Long.MAX_VALUE, 0);
            await(() -> run.probe.entered.size() == 1, "constrained grant did not admit one serial call");
            Thread.sleep(275);
            run.probe.entered.get(0).release().countDown();
            await(() -> run.probe.completed.contains(1), "expensive serial calibration did not finish");
            run.awaitTickGate();
            require(run.probe.entered.size() == 1, "short grant admitted a second operation");

            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() == 3, "serial cost prevented a cold parallel probe");
            Call first = run.probe.entered.get(1);
            Call second = run.probe.entered.get(2);
            require(first.classes().size() == 2 && second.classes().size() == 2 && run.probe.maximumCalls == 2,
                    "probe after costly serial calibration did not partition its four-class grant");
            // Two individual calls exceed 500ms in sum, while the actual wave fits in 500ms.
            Thread.sleep(285);
            first.release().countDown();
            second.release().countDown();
            await(() -> run.probe.completed.size() >= 3, "costly overlapping wave did not finish");
            run.awaitTickGate();
            require(run.probe.entered.size() == 3, "successful wave allowed extra work in its grant");

            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() >= 5, "parallel feedback treated summed API time as wall overrun");
            run.finishInstall();
            require(run.failure.get() == null, "preparation after high serial cost failed: " + run.failure.get());
            require(equalIdentities(List.of(PrepareTargets.classes()), run.probe.applied), "costly-start test lost class coverage");
            run.restore();
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Long serial costs and summed API durations do not hide a fitting overlapping wave");
    }

    private static void throughputDecisions() {
        var slow = new AgentParallelPlan();
        var initial = trial(slow, 8, 1, 8, 80, 8);
        // Each wave's native wall time was only 1, but the next grant took 80.
        // A normal serial batch already handles eight inputs in 30.
        control(slow, 8, 8, 30, 3);
        require(slow.choose(4, 8, BUDGET, 1, 4, 1) == null, "an overlapping, in-budget throughput loss was learned");
        var retry = slow.choose(4, 8, BUDGET, 1, 11, 1);
        require(retry.shape().classes() == initial.shape().classes() && retry.shape().lanes() == 2,
                "bounded retry did not compare another partition of the losing volume");

        var nearTie = new AgentParallelPlan();
        trial(nearTie, 2, 1, 2, 36, 2);
        control(nearTie, 2, 2, 30, 3);
        require(nearTie.choose(2, 2, BUDGET, 1, 4, 1) == null, "a slower cold shape was promoted inside the noise margin");

        var plan = new AgentParallelPlan();
        trial(plan, 64, 1, 16, 10, 16);
        control(plan, 16, 16, 40, 3);
        var wider = trial(plan, 64, 4, 32, 50, 32);
        control(plan, 32, 32, 60, 6);
        require(plan.choose(4, 64, BUDGET, 1, 7, 1).shape().classes() == 16,
                "wider shape lost to the incumbent per class and replaced it");
        require(wider.shape().lanes() == 4, "four-way growth lost useful lanes");

        var fewerChanges = new AgentParallelPlan();
        trial(fewerChanges, 2, 1, 2, 10, 1);
        control(fewerChanges, 2, 2, 12, 3);
        require(fewerChanges.choose(2, 2, BUDGET, 1, 4, 1) == null,
                "a slower cost per changed class was hidden by unchanged input throughput");

        var stale = new AgentParallelPlan();
        trial(stale, 2, 1, 2, 10, 2);
        control(stale, 2, 2, 20, 3);
        for (int tick = 4; tick < 20; tick++) {
            var established = stale.choose(2, 2, BUDGET, 1, tick, 1);
            require(established != null && !established.probe(), "proven shape was repeatedly benchmarked");
            stale.observed(established, tick, 1, true, true, true, 2, tick * 10L);
        }
        trial(stale, 2, 20, 2, 100, 2);
        control(stale, 2, 2, 20, 22);
        require(stale.choose(2, 2, BUDGET, 1, 23, 1) == null, "a previously learned shape ignored a fresh serial loss");

        var expensive = new AgentParallelPlan();
        int previous = 16;
        for (int i = 0; i < 16; i++) {
            long tick = 1 + i * 9L;
            long grant = i % 2 == 0 ? BUDGET : BUDGET * 7 / 8;
            var wave = expensive.choose(4, 64, grant, grant / 2, tick, i == 0 ? 1 : 64);
            require(wave != null && wave.shape().classes() <= previous,
                    "persistent overrun jumped back to a wide, unproven partition");
            expensive.observed(wave, tick, grant + 1, true, true, false, wave.shape().classes(), tick * BUDGET);
            previous = wave.shape().classes();
        }
        require(previous == 2, "persistent load did not back off to the smallest parallel partition");
        var revoked = new AgentParallelPlan();
        for (int tick = 1; tick <= 12; tick++) {
            var wave = revoked.choose(4, 64, BUDGET, BUDGET / 2, tick, 1);
            require(wave != null && wave.shape().lanes() == 4 && wave.shape().classes() == 16,
                    "incomplete grants were counted as evidence against a four-way partition");
            revoked.observed(wave, tick, 0, false, false, true, 0, tick * BUDGET);
        }
    }

    private static AgentParallelPlan.Choice trial(AgentParallelPlan plan, int limit, int tick, int classes,
                                                   long period, int outputs) {
        var choice = plan.choose(4, limit, BUDGET, 1, tick, 1);
        require(choice != null && choice.probe() && choice.shape().classes() == classes, "wrong trial volume");
        plan.observed(choice, tick, 1, true, true, true, outputs, 1000);
        var second = plan.choose(4, limit, BUDGET, 1, tick + 1, 1);
        require(choice.equals(second), "inconsistent trial shapes");
        plan.observed(second, tick + 1, 1, true, true, true, outputs, 1000 + period);
        require(plan.controlling(), "trial did not request normal serial work");
        return choice;
    }

    private static void control(AgentParallelPlan plan, int classes, int changed, long period, int tick) {
        plan.serialControl(classes, changed, true, 5000, tick);
        require(plan.controlling(), "control charged the preceding wave's grant wait to serial");
        plan.serialControl(classes, changed, true, 5000 + period, tick);
        require(!plan.controlling(), "serial control did not finish");
    }

    private static void overlappingWavesGrowToFour() throws InterruptedException {
        var targets = new ArrayList<>(List.of(PrepareTargets.rampClasses()));
        // Use distinct identities with the same class bytes under a second fixture loader.
        class Targets extends ClassLoader {
            Class<?> copy(Class<?> type) throws java.io.IOException {
                try (var bytes = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                    byte[] data = bytes.readAllBytes();
                    return defineClass(type.getName(), data, 0, data.length);
                }
            }
        }
        try {
            for (int copy = 0; copy < 3; copy++) {
                var loader = new Targets();
                for (Class<?> type : PrepareTargets.rampClasses()) targets.add(loader.copy(type));
            }
        } catch (java.io.IOException error) {
            throw new AssertionError(error);
        }
        TestRun run = new TestRun(4, 8, 0, false, false, targets.toArray(Class<?>[]::new));
        finishWithFasterOverlap(run);
        require(run.probe.maximumCalls == 4, "the preparation scheduler did not reach four actual in-flight calls");
        require(run.probe.maximumClasses > 4 && run.probe.maximumClasses <= 8, "wave did not widen within its cap");
        require(equalIdentities(targets, run.probe.applied), "ramp lost or repeated classes");
        int parallelInputs = run.probe.entered.stream().filter(Call::parallel).mapToInt(call -> call.classes().size()).sum();
        require(parallelInputs >= targets.size() / 2,
                "first wave succeeded but subsequent useful workers starved: " + parallelInputs + "/" + targets.size());
        run.restore();
        System.out.println("Four actual in-flight calls, " + parallelInputs + "/" + targets.size()
                + " loader-distinct classes processed on workers");
    }

    private static void firstGrantPartitionsRaggedBatch() throws InterruptedException {
        var targets = PrepareTargets.rampClasses();
        var run = new TestRun(4, 15, 4, false, false, targets);
        try {
            run.awaitTickGate();
            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() == 4, "cold queue did not put all four workers inside Instrumentation");
            var widths = run.probe.entered.stream().map(call -> call.classes().size()).sorted().toList();
            require(widths.equals(List.of(3, 4, 4, 4)) && run.probe.maximumCalls == 4 && run.probe.maximumClasses == 15,
                    "first grant did not distribute exactly 15 disjoint inputs: " + widths);
            run.revokeGrant();
            run.probe.unblockAll();
            await(() -> run.probe.completed.size() == 4, "ragged wave did not commit");
            run.awaitTickGate();
            require(run.probe.entered.size() == 4, "a second wave reused the revoked grant");
            run.finishInstall();
            require(run.failure.get() == null && equalIdentities(List.of(targets), run.probe.applied),
                    "ragged wave lost or repeated an input");
            run.restore();
            require(equalIdentities(List.of(targets), run.probe.restored), "ragged wave rollback lost an output");
            System.out.println("First grant: four calls in flight, lane widths 4+4+4+3, peak 15 classes, exact rollback");
        } finally {
            run.probe.unblockAll();
        }
    }

    private static void finishWithFasterOverlap(TestRun run) throws InterruptedException {
        run.fixture.probe().set((types, restoring, transform) -> run.probe.invoke(types, restoring, () -> {
            if (!restoring) {
                boolean parallel = Thread.currentThread().getName().startsWith("TickSight prepare batch ");
                Thread.sleep(parallel ? 32 : 60L * types.length);
            }
            transform.run();
        }));
        run.awaitTickGate();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (run.install.isAlive() && System.nanoTime() < deadline) {
            if (run.waitingForGrant()) run.work.tickWithoutDebt();
            run.install.join(3);
        }
        require(!run.install.isAlive() && run.failure.get() == null, "ramped installation failed: " + run.failure.get());
    }

    private static void overrunDoesNotDispatchAnotherWave() throws InterruptedException {
        TestRun run = new TestRun(true, Integer.MAX_VALUE, false);
        try {
            run.initialOverlap(TimeUnit.MILLISECONDS.toNanos(260));
            Thread.sleep(300);
            run.probe.unblockAll();
            await(() -> run.probe.completed.size() == 2, "slow wave did not finish");
            run.awaitTickGate();
            require(run.probe.entered.size() == 2, "slow wave allowed extra work on its existing grant");

            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() > 2, "first healthy grant after overrun made no progress");
            Thread.sleep(25);
            require(run.probe.entered.size() == 3, "overrun cooldown admitted a second concurrent wave");
            run.probe.unblockAll();
            run.driveUntilDone(run.install, run.probe::unblockAll);
            require(run.failure.get() == null, "overrun recovery failed: " + run.failure.get());
            require(equalIdentities(List.of(PrepareTargets.classes()), run.probe.applied), "overrun recovery lost or repeated classes");
            run.restore();
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Preparation conserves the tick grant across an overlapping overrun and recovers serially");
    }

    private static void waveAcrossTicksChargesEachIntervalOnce() throws InterruptedException {
        var fixture = AgentCancellationRegression.fixture(false);
        AgentCancellationRegression.ACTIVE.set(fixture);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        fixture.probe().set((classes, restoring, transform) -> {
            entered.countDown();
            require(release.await(2, TimeUnit.SECONDS), "accounting fixture held a call too long");
        });
        var work = new AgentWork(BUDGET, (stage, status, processed, total) -> { },
                null, () -> CLASS_CAP, false, null, () -> new Class<?>[0], 2);
        AgentWork.Stage stage = work.new Stage("cross-tick accounting", 2);
        long initialGrant = TimeUnit.MILLISECONDS.toNanos(260);
        work.tick(BUDGET - initialGrant, BUDGET, 0, Long.MAX_VALUE, 0);
        AgentWork.ParallelGrant grant = stage.beforeParallel(() -> false, 2).grant();
        require(grant != null && grant.cost() == initialGrant, "wrong shared reservation on the originating tick");

        AgentWork.NativeCall first = new AgentWork.NativeCall();
        AgentWork.NativeCall second = new AgentWork.NativeCall();
        var failure = new AtomicReference<Throwable>();
        Thread one = worker(() -> invokeLane(fixture, stage, grant, first, PrepareTargets.Root.class), failure);
        Thread two = worker(() -> invokeLane(fixture, stage, grant, second, PrepareTargets.Leaf.class), failure);
        try {
            require(entered.await(2, TimeUnit.SECONDS), "accounting fixture did not overlap its two calls");
            Thread.sleep(285);
            work.tickWithoutDebt();
            long boundary = stateNanos(work, "heartbeat");
            Thread.sleep(25);
            release.countDown();
            one.join(2_000);
            two.join(2_000);
            require(!one.isAlive() && !two.isAlive() && failure.get() == null, "accounting fixture lost a completed lane");

            long earliest = Math.min(stateNanos(first, "start"), stateNanos(second, "start"));
            long latest = Math.max(stateNanos(first, "end"), stateNanos(second, "end"));
            long originatingOverrun = boundary - earliest - initialGrant;
            long currentTail = latest - boundary;
            require(originatingOverrun > 0 && currentTail > 0 && currentTail < BUDGET,
                    "fixture did not produce an overrun followed by overlapping work in the next tick");

            stage.finishParallel(grant, List.of(first, second), 0);
            require(stateNanos(work, "spent") == currentTail, "latest tick counted overlapping work twice");
            require(stateNanos(work, "overrunDebt") == originatingOverrun, "originating tick overrun was lost or double charged");
            work.tickWithoutDebt();
            require(stateNanos(work, "spent") == originatingOverrun && stateNanos(work, "overrunDebt") == 0,
                    "carried debt must be consumed in the next grant exactly once");
        } finally {
            release.countDown();
            work.shutdown();
        }
        System.out.println("Cross-tick waves charge elapsed time and overrun debt once despite overlapping calls");
    }

    private static void invokeLane(AgentCancellationRegression.Fixture fixture, AgentWork.Stage stage,
                                   AgentWork.ParallelGrant grant, AgentWork.NativeCall call, Class<?> target) {
        require(stage.beginParallel(grant, () -> false), "accounting fixture worker was denied on its originating tick");
        try {
            call.invoke(fixture.instrumentation(), new Class<?>[]{target});
        } catch (UnmodifiableClassException unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    private static long stateNanos(Object source, String fieldName) {
        try {
            var field = source.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.getLong(source);
        } catch (ReflectiveOperationException unexpected) {
            throw new AssertionError("Unable to read regression timing field " + fieldName, unexpected);
        }
    }

    private static void liveWorkerLimit() throws InterruptedException {
        var threads = new AtomicInteger(1);
        var targets = PrepareTargets.rampClasses();
        TestRun run = new TestRun(threads::get, () -> 8, 5, false, false, targets);
        try {
            run.awaitTickGate();
            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() == 1, "initial serial call missing");
            require(!run.probe.entered.get(0).parallel(), "worker limit one admitted parallel work");
            threads.set(4);
            run.revokeGrant();
            run.probe.unblockAll();
            run.awaitTickGate();
            run.work.tickWithoutDebt();
            await(() -> run.probe.entered.size() == 5, "live increase did not admit four lanes on the same queue");
            require(run.probe.maximumCalls == 4, "live increase did not overlap four calls");
            threads.set(1);
            run.revokeGrant();
            run.finishInstall();
            require(run.failure.get() == null && run.probe.entered.size() > 5, "live decrease lost the rest of the queue");
            require(run.probe.entered.stream().skip(5).noneMatch(Call::parallel), "a new wave exceeded the reduced worker limit");
            require(equalIdentities(List.of(targets), run.probe.applied), "live worker limit lost or repeated classes");
            run.restore();
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Live worker limit switches 1/4/1 in one preparation without losing classes");
    }

    private static void serialDefault() throws InterruptedException {
        TestRun run = new TestRun(false, 0, false);
        run.finishInstall();
        require(run.failure.get() == null, "serial install failed: " + run.failure.get());
        require(run.probe.maximumCalls == 1, "default work was not serial");
        require(equalIdentities(List.of(PrepareTargets.classes()), run.probe.applied), "serial class coverage changed");
        run.restore();
        System.out.println("Preparation default stays serial");
    }

    private static void overlappingBatchesAndSharedGate() throws InterruptedException {
        TestRun run = new TestRun(true, 2, false);
        try {
            run.initialOverlap();
            run.revokeGrant();
            Call firstArrival = run.probe.entered.get(0);
            Call secondArrival = run.probe.entered.get(1);
            List<Class<?>> selection = List.of(run.fixture.loaded().get());
            boolean firstSubmittedFirst = selection.indexOf(firstArrival.classes().get(0))
                    < selection.indexOf(secondArrival.classes().get(0));
            // Worker entry order can differ from the coordinator's class queue order.
            Call earlierSubmission = firstSubmittedFirst ? firstArrival : secondArrival;
            Call laterSubmission = firstSubmittedFirst ? secondArrival : firstArrival;
            laterSubmission.release().countDown();
            await(() -> run.probe.completed.contains(laterSubmission.number()),
                    "later submitted JVM call did not finish first");
            require(!run.probe.completed.contains(earlierSubmission.number()),
                    "fixture did not deliver out-of-order completion");
            earlierSubmission.release().countDown();
            await(() -> run.probe.completed.contains(earlierSubmission.number()), "earlier submitted JVM call did not finish");
            run.awaitTickGate();
            require(run.probe.entered.size() == 2, "new call used a revoked/shared grant");
            run.finishInstall();
            require(run.failure.get() == null, "parallel install failed: " + run.failure.get());
            require(equalIdentities(List.of(PrepareTargets.classes()), run.probe.applied),
                    "parallel path lost or repeated physical classes");
            run.restore();
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Preparation peak two, disjoint class identities, one tick gate and out-of-order completion");
    }

    private static void isolatedBatchRetry() throws InterruptedException {
        Class<?>[] targets = PrepareTargets.rampClasses();
        TestRun run = new TestRun(2, CLASS_CAP, 0, true, false, targets);
        try {
            finishWithFasterOverlap(run);
            require(run.failure.get() == null, "rejected wide batch escaped fallback: " + run.failure.get());
            Call rejected = run.probe.rejected;
            require(rejected != null, "fixture did not exercise a native batch rejection");
            for (Class<?> type : rejected.classes()) {
                require(run.probe.entered.stream().anyMatch(call -> call.number() > rejected.number()
                                && call.classes().contains(type) && call.classes().size() < rejected.classes().size()),
                        "rejected batch did not retry a smaller group for " + type);
            }
            require(equalIdentities(List.of(targets), run.probe.applied),
                    "rejected batch lost or duplicated committed classes");
            run.restore();
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Preparation batch retry preserves successful class coverage");
    }

    private static void lateQueuePartitionsAndBisects() throws InterruptedException {
        TestRun run = new TestRun(4, 16, 0, true, false, new Class<?>[0]);
        run.finishInstall();
        require(run.failure.get() == null, "could not register late queue fixture");
        Class<?>[] targets = PrepareTargets.rampClasses();
        run.fixture.loaded().set(targets);
        for (Class<?> type : targets) run.session.observeDefinition(type.getClassLoader(), type.getName());
        var fourLanes = new CountDownLatch(4);
        run.fixture.probe().set((types, restoring, transform) -> {
            if (!restoring && fourLanes.getCount() != 0) {
                fourLanes.countDown();
                require(fourLanes.await(2, TimeUnit.SECONDS), "late queue did not start four native lanes");
            }
            run.probe.invoke(types, restoring, transform);
        });
        run.work.transition(true);
        Thread refresh = worker(() -> run.session.refreshDefinitions(() -> false), run.failure);
        // All four native entries must consume this same tick's reservation.
        // Advancing synthetic ticks while a lane is at the barrier would revoke its peers.
        await(() -> run.waitingForGrant(refresh), "late refresh did not reach the tick gate");
        run.work.tickWithoutDebt();
        require(fourLanes.await(2, TimeUnit.SECONDS), "late refresh did not admit four lanes on its first grant");
        run.driveUntilDone(refresh);
        if (run.failure.get() != null) throw new AssertionError("late refresh worker failed", run.failure.get());
        require(!run.session.hasPendingDefinitions(), "late queue retained settled stamps");
        Call rejected = run.probe.rejected;
        require(rejected != null && rejected.classes().size() == 4, "late fixture did not reject a four-class lane");
        require(run.probe.entered.stream().anyMatch(call -> call.number() > rejected.number()
                        && call.classes().size() == 2 && rejected.classes().containsAll(call.classes())),
                "late rejection expanded directly into individual calls");
        require(equalIdentities(List.of(targets), run.probe.applied), "late queue lost or duplicated accepted identities");
        run.restore();
        require(equalIdentities(List.of(targets), run.probe.restored), "late queue lost rollback identities");
        System.out.println("Late queue: four admitted lanes, isolated group rejection, successful halves, 28 unique restores");
    }

    private static void cancellationDuringOverlap() throws InterruptedException {
        TestRun run = new TestRun(true, 2, false, true);
        try {
            run.initialOverlap();
            int inFlightInputs = run.probe.entered.stream().mapToInt(call -> call.classes().size()).sum();
            await(() -> run.fixture.changedCallbacks().get() == inFlightInputs,
                    "in-flight callbacks did not emit class bytes for every input");
            run.session.cancelInstall();
            run.finishInstall();
            require(run.failure.get() instanceof CancellationException, "live cancel failed: " + run.failure.get());
            require(run.probe.entered.size() == 2, "live cancel admitted additional install work");
            require(!run.probe.restored.isEmpty() && run.fixture.transformers().isEmpty(),
                    "live cancel did not physically restore the in-flight outputs");
            require(equalIdentities(run.probe.applied, run.probe.restored),
                    "live cancel did not restore all successful in-flight outputs");
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Preparation live cancellation stops dispatch and restores committed classes");
    }

    static void exitDuringParallelInstall() throws InterruptedException {
        TestRun run = new TestRun(true, 2, false);
        try {
            run.initialOverlap();
            Thread shutdown = worker(CallRecorder::beginJvmShutdown, run.failure);
            shutdown.join(2_000);
            require(!shutdown.isAlive(), "JVM exit waited for active parallel Instrumentation");
            run.install.join(2_000);
            require(!run.install.isAlive(), "parallel preparation waited for native completion during process exit");
            require(run.probe.entered.size() == 2 && run.probe.restored.isEmpty(),
                    "the process exit dispatched a new installation or rollback");
            require(run.failure.get() instanceof CancellationException, "exit was not normal cancellation: " + run.failure.get());
        } finally {
            run.probe.unblockAll();
        }
        System.out.println("Preparation true process exit admits no new install or rollback");
    }

    private static boolean equalIdentities(List<Class<?>> first, List<Class<?>> second) {
        return first.size() == second.size() && first.containsAll(second) && second.containsAll(first);
    }

    private static Thread worker(Runnable action, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try { action.run(); }
            catch (Throwable error) { failure.compareAndSet(null, error); }
        }, "ticksight-prepare-concurrency-test");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void await(BooleanSupplier ready, String message) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!ready.getAsBoolean() && System.nanoTime() < until) Thread.sleep(1);
        require(ready.getAsBoolean(), message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
