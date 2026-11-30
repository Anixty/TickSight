package net.anixty.ticksight.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One non-accumulating grant per server tick, shared by installation and restoration. */
public final class AgentWork {
    private static final long STAGE_SUMMARY_INTERVAL = 2_000_000_000L;
    private static final long STALE_HEARTBEAT = 2_000_000_000L;
    private static final long SHUTDOWN_CLASS_INTERVAL = 20_000_000L;
    private static final long BOUNDARY_POST_FRESHNESS = 50_000_000L;
    private static final long PARALLEL_TICK_WAIT = 1_250_000_000L;
    static final int DEFAULT_CLASSES_PER_BATCH = 64;
    static final int MAX_CLASSES_PER_BATCH = 256;
    static final int MAX_PREPARE_THREADS = 8;
    private static final long MAX_ADAPTIVE_SLICE_NANOS = 500_000_000L;
    private static final int MAX_RECOVERY_TICKS = 24;
    private static final boolean MEASURE = Boolean.getBoolean("ticksight.agent.measureTransitions");
    private static final ThreadLocal<NativeCall> MEASURED_CALL = MEASURE ? new ThreadLocal<>() : null;

    static ClassFileTransformer measured(ClassFileTransformer transformer) {
        if (!MEASURE) return transformer;
        return new ClassFileTransformer() {
            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) throws IllegalClassFormatException {
                NativeCall call = type == null ? null : MEASURED_CALL.get();
                if (call == null || call.inCallback || !call.requested(type))
                    return transformer.transform(module, loader, name, type, domain, bytes);
                // Own outer callback wall time on the JVM caller thread, including any work it invokes.
                call.inCallback = true;
                long started = System.nanoTime();
                try {
                    byte[] output = transformer.transform(module, loader, name, type, domain, bytes);
                    if (output != null) call.callbackOutputs++;
                    return output;
                } finally {
                    call.callbackNanos += System.nanoTime() - started;
                    call.callbacks++;
                    call.inCallback = false;
                }
            }
        };
    }

    public interface Listener {
        void update(String stage, String status, int processed, int total);
        default int progressIntervalSeconds() { return 7; }
    }

    public interface TickBoundary {
        void completed(Object server);
    }

    private final LongSupplier configuredBudget;
    private volatile long budget;
    private final Listener listener;
    private final TickBoundary boundary;
    private final IntSupplier classesPerBatch;
    private final boolean dedicatedServer;
    private final java.nio.file.Path cacheDirectory;
    private final Supplier<Class<?>[]> locationContracts;
    private final IntSupplier configuredThreads;
    private long heartbeat = System.nanoTime();
    private long tickGrant;
    private volatile long lastProgress = heartbeat;
    private long spent;
    private long overrunDebt;
    private long allowance;
    private long parallelWatchdogRoom;
    private long waveTick = Long.MIN_VALUE;
    private long serialTick = Long.MIN_VALUE;
    private final AgentParallelPlan.Floor nativeFloor = new AgentParallelPlan.Floor();
    private long lastShutdownClass;
    private volatile boolean shutdown;
    private boolean recovering;
    private boolean boundaryBootstrapAttempted;
    private boolean boundaryBootstrapUsedOnPost;
    private long boundaryPostNanos;
    private long boundaryPostWindow;
    private long boundaryAllowance;
    private volatile boolean boundaryAvailable;
    private volatile boolean transitioning = true;
    private Thread startupThread;
    private BooleanSupplier startupStopping;
    private volatile boolean pauseRequested;
    private boolean parked;
    private volatile long lastResumeNanos = Long.MIN_VALUE;

    public AgentWork(long budget, Listener listener, TickBoundary boundary) {
        this(budget, listener, boundary, () -> DEFAULT_CLASSES_PER_BATCH);
    }

    public AgentWork(long budget, Listener listener, TickBoundary boundary, IntSupplier classesPerBatch) {
        this(budget, listener, boundary, classesPerBatch, false, null, () -> new Class<?>[0]);
    }

    public AgentWork(long budget, Listener listener, TickBoundary boundary, IntSupplier classesPerBatch,
                     boolean dedicatedServer, java.nio.file.Path cacheDirectory, Supplier<Class<?>[]> locationContracts) {
        this(budget, listener, boundary, classesPerBatch, dedicatedServer, cacheDirectory, locationContracts, 1);
    }

    public AgentWork(long budget, Listener listener, TickBoundary boundary, IntSupplier classesPerBatch,
                     boolean dedicatedServer, java.nio.file.Path cacheDirectory, Supplier<Class<?>[]> locationContracts,
                     int prepareThreads) {
        this(() -> budget, listener, boundary, classesPerBatch, dedicatedServer, cacheDirectory,
                locationContracts, prepareThreads);
    }

    public AgentWork(LongSupplier budgetNanos, Listener listener, TickBoundary boundary, IntSupplier classesPerBatch,
                     boolean dedicatedServer, java.nio.file.Path cacheDirectory, Supplier<Class<?>[]> locationContracts,
                     int prepareThreads) {
        this(budgetNanos, listener, boundary, classesPerBatch, dedicatedServer, cacheDirectory,
                locationContracts, () -> prepareThreads);
    }

    public AgentWork(LongSupplier budgetNanos, Listener listener, TickBoundary boundary, IntSupplier classesPerBatch,
                     boolean dedicatedServer, java.nio.file.Path cacheDirectory, Supplier<Class<?>[]> locationContracts,
                     IntSupplier configuredThreads) {
        this.configuredBudget = budgetNanos;
        this.budget = budgetNanos.getAsLong();
        if (budget <= 0) throw new IllegalArgumentException("The retransform budget must be positive");
        int prepareThreads = configuredThreads.getAsInt();
        if (prepareThreads < 1 || prepareThreads > MAX_PREPARE_THREADS)
            throw new IllegalArgumentException("The preparation thread count must be between 1 and " + MAX_PREPARE_THREADS);
        this.listener = listener;
        this.boundary = boundary;
        this.classesPerBatch = classesPerBatch;
        this.dedicatedServer = dedicatedServer;
        this.cacheDirectory = cacheDirectory;
        this.locationContracts = locationContracts;
        this.configuredThreads = configuredThreads;
    }

    int prepareThreads() { return Math.min(MAX_PREPARE_THREADS, Math.max(1, configuredThreads.getAsInt())); }

    int maximumClassesPerBatch() {
        return Math.min(MAX_CLASSES_PER_BATCH, Math.max(1, classesPerBatch.getAsInt()));
    }

    /** Time budget sampled for the latest grant, or the starting value before the first tick. */
    public long budgetNanos() { return budget; }

    // Scoped to the initial installation coordinator, including rollback on failure.
    void runAtStartup(BooleanSupplier stopping, Runnable install) {
        startupStopping = java.util.Objects.requireNonNull(stopping);
        startupThread = Thread.currentThread();
        try {
            install.run();
        } finally {
            startupThread = null;
            startupStopping = null;
        }
    }

    void checkStartupCancellation() {
        if (Thread.currentThread() == startupThread && (shutdown || startupStopping.getAsBoolean())) {
            if (pauseRequested) resume();
            throw new CancellationException("Startup preparation cancelled");
        }
    }

    // Reflection can link parameter/return types on the prepare worker. Charge small
    // slices to the same grants without feeding CPU/loader work to the JVM batch model.
    long paceSelection(long started, BooleanSupplier cancelled) {
        if (pauseRequested) pauseCheckpoint(false, cancelled);
        if (Thread.currentThread() == startupThread) {
            checkStartupCancellation();
            return started;
        }
        started = Math.max(started, lastResumeNanos);
        long now = System.nanoTime();
        long selectionBudget = budget;
        if (now - started < Math.min(1_000_000L, selectionBudget)) return started;
        charge(started, now, selectionBudget, selectionBudget);
        while (!await(false, cancelled, 0)) { /* wait for the next tick grant */ }
        return System.nanoTime();
    }

    Class<?>[] locationContracts() { return locationContracts.get(); }

    java.nio.file.Path cacheDirectory() { return cacheDirectory; }

    boolean dedicatedServer() { return dedicatedServer; }
    boolean needsBoundary() { return boundary != null; }
    void boundaryInstalled() { boundaryAvailable = true; }
    void boundaryRemoved() { boundaryAvailable = false; }
    synchronized void transition(boolean active) {
        if (active && !transitioning) {
            heartbeat = System.nanoTime();
            tickGrant++;
            lastProgress = heartbeat;
            allowance = 0;
            spent = 0;
            overrunDebt = 0;
        }
        transitioning = active;
        if (!active) clearPause();
    }

    /** Stop admitting transition work. The command thread never waits for a JVM call. */
    public synchronized void pause() {
        if (pauseRequested || shutdown) return;
        pauseRequested = true;
        revokeGrant();
        notifyAll();
    }

    public synchronized void resume() {
        if (pauseRequested) {
            clearPause();
            lastResumeNanos = System.nanoTime();
            revokeGrant();
        }
        notifyAll();
    }

    public boolean isPauseRequested() { return pauseRequested; }

    /** Only the coordinator acknowledges this after any in-flight wave has settled. */
    public synchronized boolean isPaused() { return pauseRequested && parked; }

    private void clearPause() {
        parked = false;
        pauseRequested = false;
        notifyAll();
    }

    private void revokeGrant() {
        heartbeat = System.nanoTime();
        tickGrant++;
        allowance = 0;
        spent = 0;
        boundaryPostWindow = 0;
        parallelWatchdogRoom = 0;
    }

    synchronized void pauseCheckpoint(boolean restore, BooleanSupplier cancelled) {
        while (pauseRequested) {
            AgentSession.checkJvmRunning();
            if (!restore) checkStartupCancellation();
            if (!restore && cancelled.getAsBoolean()) throw new CancellationException("TickSight installation cancelled");
            parked = true;
            waitForTick();
        }
    }

    void completedTick(Object server) {
        if (!boundaryAvailable || !transitioning || pauseRequested || AgentSession.jvmShuttingDown()) return;
        try {
            boundary.completed(server);
        } catch (Exception | LinkageError error) {
            boundaryRemoved();
            System.err.println("[TickSight] Tick deadline reset failed: " + error);
        }
    }

    public synchronized boolean startBoundaryTick() {
        if (boundary == null || boundaryBootstrapAttempted || !transitioning || shutdown || pauseRequested) return false;
        // Starting the next real tick invalidates the previous POST immediately.
        boundaryPostWindow = 0;
        return true;
    }

    public void tick(long debtNanos, long maxDebtNanos) {
        tick(debtNanos, maxDebtNanos, -1, 0, 0);
    }

    public synchronized void tick(long debtNanos, long maxDebtNanos, long tickDurationNanos, long watchdogNanos, long postNanos) {
        boundaryBootstrapUsedOnPost = false;
        if (boundaryAvailable || pauseRequested) return;
        refreshBudget();
        long now = System.nanoTime();
        long interval = now - heartbeat;
        heartbeat = now;
        tickGrant++;
        spent = 0;
        boundaryPostWindow = 0;
        if (boundary != null && !boundaryBootstrapAttempted && tickDurationNanos >= 0 && tickDurationNanos < maxDebtNanos) {
            // The real watchdog still includes historical scheduling debt until the hook is active.
            long margin = watchdogNanos - Math.max(0, debtNanos);
            boundaryPostNanos = postNanos;
            boundaryAllowance = Math.min(budget, Math.min(maxDebtNanos, MAX_ADAPTIVE_SLICE_NANOS));
            if (margin > maxDebtNanos) boundaryPostWindow = Math.min(BOUNDARY_POST_FRESHNESS, margin - maxDebtNanos);
        }
        // Vanilla's watchdog checks distance from the scheduled tick deadline,
        // so a succession of individually short pauses can still exhaust its headroom.
        long recoverTo = maxDebtNanos / 2;
        recovering = debtNanos >= maxDebtNanos || interval >= maxDebtNanos
                || recovering && debtNanos > recoverTo;
        allowance = recovering ? 0 : Math.min(budget, maxDebtNanos - Math.max(0, debtNanos));
        parallelWatchdogRoom = watchdogRoom(watchdogNanos, debtNanos, Math.max(0, tickDurationNanos));
        chargeTickDebt();
        notifyAll();
    }

    public void tickWithoutDebt() {
        tickWithoutDebt(Long.MAX_VALUE, 0);
    }

    public synchronized void tickWithoutDebt(long watchdogNanos, long completedTickNanos) {
        if (boundaryBootstrapUsedOnPost || pauseRequested) return;
        refreshBudget();
        heartbeat = System.nanoTime();
        tickGrant++;
        spent = 0;
        recovering = false;
        allowance = budget;
        parallelWatchdogRoom = watchdogRoom(watchdogNanos, 0, completedTickNanos);
        chargeTickDebt();
        notifyAll();
    }

    private long watchdogRoom(long watchdog, long debt, long tickDuration) {
        if (tickDuration < 0) return 0;
        if (watchdog <= 0 || watchdog == Long.MAX_VALUE) return Long.MAX_VALUE;
        if (tickDuration >= watchdog / 2) return 0;
        long reserve = Math.min(budget, MAX_ADAPTIVE_SLICE_NANOS);
        return Math.max(0, watchdog - Math.min(watchdog, Math.max(0, debt)) - reserve);
    }

    private void chargeTickDebt() {
        spent = Math.min(allowance, overrunDebt);
        overrunDebt -= spent;
    }

    private void refreshBudget() {
        budget = Math.max(1L, configuredBudget.getAsLong());
        overrunDebt = Math.min(overrunDebt, maximumDebt());
    }

    public synchronized void shutdown() {
        shutdown = true;
        clearPause();
    }

    synchronized void wake() { notifyAll(); }

    private synchronized boolean await(boolean restore, BooleanSupplier cancelled, long minimumCost) {
        pauseCheckpoint(restore, cancelled);
        AgentSession.checkJvmRunning();
        if (!restore && cancelled.getAsBoolean()) throw new CancellationException("TickSight installation cancelled");
        // A wave takes the class capacity of its grant even when it costs less than reserved.
        long now = System.nanoTime();
        if (!shutdown && (!restore || now - heartbeat < STALE_HEARTBEAT) && waveTick != tickGrant && spent < allowance
                && (spent == 0 || allowance - spent >= minimumCost)) return true;
        // An integrated world that has actually closed cannot supply further ticks.
        // A stalled live server still owns its budget; wait for its heartbeat.
        if (restore && shutdown && now - lastShutdownClass >= SHUTDOWN_CLASS_INTERVAL) {
            lastShutdownClass = now;
            return true;
        }
        waitForTick();
        return false;
    }

    private void waitForTick() {
        try {
            wait(20);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while pacing TickSight retransformation", error);
        }
    }

    private synchronized void charge(long started, long ended, long allowedAtStart, long budgetAtStart) {
        long current = Math.max(0, ended - Math.max(started, heartbeat));
        long elapsed = ended - started;
        long excess = elapsed - budgetAtStart;
        if (budgetAtStart != budget && started < heartbeat) {
            // A running JVM call can straddle a setting change. Its old interval
            // used the old budget and only the tail belongs to the new grant.
            excess = Math.max(0, elapsed - current - budgetAtStart)
                    + Math.max(0, current - Math.max(0, allowance - spent));
        }
        spent += current;
        if (elapsed > allowedAtStart) spent = Math.max(spent, allowance);
        carryDebt(excess);
    }

    private long maximumDebt() {
        return Math.min(MAX_ADAPTIVE_SLICE_NANOS, Math.min(MAX_ADAPTIVE_SLICE_NANOS, budget) * MAX_RECOVERY_TICKS);
    }

    private void carryDebt(long excess) {
        if (excess > 0) overrunDebt = Math.min(maximumDebt(), overrunDebt + excess);
    }

    private synchronized boolean waitingForServer() {
        return recovering || System.nanoTime() - heartbeat >= STALE_HEARTBEAT;
    }

    record ParallelGrant(long tick, long available, AgentParallelPlan.Choice choice) {
        long cost() { return choice.reservation(); }
        int classes() { return choice.shape().classes(); }
        int width(int lane) { return choice.shape().width(lane); }
        int batches() { return choice.shape().lanes(); }
    }

    record InstallStep(long started, ParallelGrant grant) { }

    static final class NativeCall {
        private Class<?>[] types;
        private long start;
        private long end;
        private boolean invoked;
        private boolean applied;
        private boolean inCallback;
        private long callbackNanos;
        private int callbacks;
        private int callbackOutputs;

        private boolean requested(Class<?> type) {
            for (Class<?> candidate : types) if (candidate == type) return true;
            return false;
        }

        void invoke(Instrumentation instance, Class<?>[] types) throws UnmodifiableClassException {
            AgentSession.checkJvmRunning();
            boolean measureCallbacks = MEASURE && MEASURED_CALL.get() == null;
            callbackNanos = 0;
            callbacks = 0;
            callbackOutputs = 0;
            if (measureCallbacks) {
                this.types = types;
                MEASURED_CALL.set(this);
            }
            invoked = true;
            applied = false;
            start = System.nanoTime();
            try {
                instance.retransformClasses(types);
                applied = true;
            } finally {
                end = System.nanoTime();
                if (measureCallbacks) {
                    MEASURED_CALL.remove();
                    this.types = null;
                }
            }
        }
    }

    Stage locationsInstallStage(int total, Stage mainQueue) {
        AgentBatchPlan.WidthHint hint = mainQueue == null ? null : mainQueue.plan.startingHint(
                Math.min(total, maximumClassesPerBatch()), Math.min(budget, MAX_ADAPTIVE_SLICE_NANOS));
        return new Stage("install", total, true, hint);
    }

    final class Stage {
        private final boolean startup = Thread.currentThread() == startupThread;
        private final String name;
        private final int total;
        private final long started = System.nanoTime();
        private int processed;
        private int operations;
        private int failedCalls;
        private int failedSingleCalls;
        private long failedApiNanos;
        private int freshCalls;
        private int delayedTails;
        private int largestBatch;
        private int attemptedClasses;
        private int overrunCalls;
        private long retransformNanos;
        private long sliceNanos;
        private long waitingNanos;
        private long waitingSince;
        private long maximumCallNanos;
        private final int[] operationsBySize = new int[MAX_CLASSES_PER_BATCH + 1];
        private final long[] nanosBySize = MEASURE ? new long[MAX_CLASSES_PER_BATCH + 1] : null;
        private final int[] failedBySize = MEASURE ? new int[MAX_CLASSES_PER_BATCH + 1] : null;
        private final long[] failedNanosBySize = MEASURE ? new long[MAX_CLASSES_PER_BATCH + 1] : null;
        private final long[] callbackNanosBySize = MEASURE ? new long[MAX_CLASSES_PER_BATCH + 1] : null;
        private final NativeCall serial = new NativeCall();
        private int callbacks;
        private int callbackOutputs;
        private boolean reported;
        private final AgentBatchPlan plan;
        private AgentBatchPlan.WidthHint startingHint;
        private int selectedHintWidth;
        private long allowanceAtSelection;
        private long budgetAtSelection;
        private long selectedTick;
        private boolean freshAtSelection;
        private long limitAtSelection;
        private int callsAtSelection;
        private boolean lastCallApplied;
        private long lastApiNanos;
        private final AgentParallelPlan parallelPlan = new AgentParallelPlan();
        private int controlOutputs;
        private int failuresBeforeControl;
        private int serialControls;
        private ParallelGrant parallelAtSelection;
        private long lastParallelWaitTick = Long.MIN_VALUE;
        private int peakInFlight;
        MethodWorkers methodWorkers;
        private int parallelWaves;
        private int parallelProbes;
        private int parallelPeakLanes;
        private int parallelOverruns;
        private int overlappingWaves;
        private int parallelRejectStale;
        private int parallelRejectHealth;
        private int parallelRejectBudget;
        private int parallelRejectCooldown;
        private int parallelRejectUsed;
        private int parallelCalls;
        private int parallelAttemptedClasses;
        private int parallelAppliedClasses;
        private int parallelAppliedOutputs;
        private final int[] parallelWidths = new int[MAX_CLASSES_PER_BATCH + 1];
        private int parallelExpired;
        private int maxParallelClasses;
        private long parallelReserved;
        private long maxParallelReservation;
        private long parallelApi;
        private long parallelWall;
        private long maximumParallelWall;

        Stage(String name, int total) {
            this(name, total, false, null);
        }

        private Stage(String name, int total, boolean locationsPreparation, AgentBatchPlan.WidthHint hint) {
            this.name = name;
            this.total = total;
            this.plan = new AgentBatchPlan(locationsPreparation);
            this.startingHint = hint;
        }

        private void update(String status) {
            try {
                listener.update(name, status, processed, total);
            } catch (RuntimeException | LinkageError error) {
                System.err.println("[TickSight] Could not report agent progress: " + error);
            }
        }

        private void progress() {
            long now = System.nanoTime();
            int seconds = listener.progressIntervalSeconds();
            if (seconds > 0 && now - lastProgress >= seconds * 1_000_000_000L) {
                reported = true;
                update(!startup && waitingForServer() ? "waiting" : "progress");
                log("progress", now);
                lastProgress = System.nanoTime();
            }
        }

        long beforeBoundary(BooleanSupplier cancelled) {
            if (startup) {
                long start = beforeStartup(false, cancelled);
                synchronized (AgentWork.this) { boundaryBootstrapAttempted = true; }
                return start;
            }
            waitingSince = System.nanoTime();
            while (true) {
                synchronized (AgentWork.this) {
                    pauseCheckpoint(false, cancelled);
                    AgentSession.checkJvmRunning();
                    if (cancelled.getAsBoolean() || shutdown)
                        throw new CancellationException("TickSight tick completion installation cancelled");
                    long now = System.nanoTime();
                    long postAge = now - boundaryPostNanos;
                    if (boundary != null && transitioning && !boundaryBootstrapAttempted
                            && spent == 0 && postAge >= 0 && postAge < boundaryPostWindow) {
                        boundaryBootstrapAttempted = true;
                        boundaryBootstrapUsedOnPost = true;
                        spent = allowance;
                        allowanceAtSelection = boundaryAllowance;
                        budgetAtSelection = budget;
                        freshAtSelection = true;
                        callsAtSelection = operations;
                        waitingNanos += now - waitingSince;
                        waitingSince = 0;
                        return now;
                    }
                    waitForTick();
                }
                progress();
            }
        }

        long before(boolean restore, BooleanSupplier cancelled) {
            return before(restore, cancelled, 1);
        }

        long before(boolean restore, BooleanSupplier cancelled, int remaining) {
            return before(restore, cancelled, remaining, false);
        }

        InstallStep beforeParallel(BooleanSupplier cancelled, int remaining) {
            boolean control = parallelPlan.controlling();
            controlOutputs = 0;
            failuresBeforeControl = failedCalls;
            boolean allowParallel = startingHint == null && !control && !nativeFloor.suppressed();
            long started = before(false, cancelled, remaining, allowParallel);
            if (!control && parallelAtSelection == null) parallelPlan.interruptTrial();
            return new InstallStep(started, parallelAtSelection);
        }

        void serialOutputs(Class<?>[] types, java.util.Set<Class<?>> changed) {
            if (!parallelPlan.controlling()) return;
            for (Class<?> type : types) if (changed.contains(type)) controlOutputs++;
        }

        void afterSerialStep(int count) {
            if (!parallelPlan.controlling()) return;
            long tick;
            synchronized (AgentWork.this) { tick = tickGrant; }
            parallelPlan.serialControl(count, controlOutputs, failuresBeforeControl == failedCalls, System.nanoTime(), tick);
            if (!parallelPlan.controlling()) serialControls++;
        }

        private long before(boolean restore, BooleanSupplier cancelled, int remaining, boolean preferParallel) {
            if (startup) return beforeStartup(restore, cancelled);
            waitingSince = System.nanoTime();
            boolean delayed = false;
            long delayedHeartbeat = 0;
            long delayedAt = 0;
            long parallelWaitUntil = 0;
            long lastAttemptTick = Long.MIN_VALUE;
            parallelAtSelection = null;
            while (true) {
                permit: synchronized (AgentWork.this) {
                    pauseCheckpoint(restore, cancelled);
                    AgentSession.checkJvmRunning();
                    if (!restore && cancelled.getAsBoolean()) throw new CancellationException("TickSight installation cancelled");
                    int maximum = Math.min(maximumClassesPerBatch(), remaining);
                    long minimumCost = plan.minimumCost(maximum);
                    long grant = Math.min(allowance, MAX_ADAPTIVE_SLICE_NANOS);
                    long available = shutdown ? 0 : Math.min(MAX_ADAPTIVE_SLICE_NANOS, Math.max(0, allowance - spent));
                    boolean fresh = available > 0 && spent == 0;
                    long now = System.nanoTime();
                    boolean tryParallel = preferParallel && maximum >= 2 && prepareThreads() > 1 && !shutdown;
                    if (tryParallel && lastAttemptTick != tickGrant) {
                        lastAttemptTick = tickGrant;
                        selectedTick = tickGrant;
                        parallelAtSelection = reserveParallel(remaining);
                        if (parallelAtSelection != null) {
                            freshAtSelection = fresh;
                            break;
                        }
                    }
                    if (tryParallel && parallelPlan.ready(tickGrant)
                            && (serialTick == tickGrant || now - heartbeat >= BOUNDARY_POST_FRESHNESS)) {
                        if (parallelWaitUntil == 0 && lastParallelWaitTick != tickGrant) {
                            lastParallelWaitTick = tickGrant;
                            parallelWaitUntil = now + PARALLEL_TICK_WAIT;
                        }
                        if (parallelWaitUntil != 0 && now - parallelWaitUntil < 0) {
                            waitForTick();
                            break permit;
                        }
                    }
                    // Never spend more than a measured fitting call's wall time waiting for a better width.
                    boolean defer = !fresh && available > 0 && available >= minimumCost
                            && (!delayed || delayedHeartbeat == heartbeat && System.nanoTime() - delayedAt < Math.min(minimumCost, grant))
                            && plan.deferTail(maximum, available, grant);
                    if (defer && !delayed) {
                        delayed = true;
                        delayedHeartbeat = heartbeat;
                        delayedAt = System.nanoTime();
                        delayedTails++;
                    }
                    if (await(restore, cancelled, defer ? Long.MAX_VALUE : minimumCost)) {
                        freshAtSelection = fresh;
                        allowanceAtSelection = available;
                        budgetAtSelection = budget;
                        selectedTick = tickGrant;
                        break;
                    }
                }
                progress();
            }
            waitingNanos += System.nanoTime() - waitingSince;
            waitingSince = 0;
            if (parallelAtSelection != null) return System.nanoTime();
            if (!preferParallel || prepareThreads() == 1) progress();
            limitAtSelection = plan.selectionLimit(allowanceAtSelection, Math.min(budgetAtSelection, MAX_ADAPTIVE_SLICE_NANOS), freshAtSelection);
            callsAtSelection = operations;
            return System.nanoTime();
        }

        private long beforeStartup(boolean restore, BooleanSupplier cancelled) {
            if (!restore) checkStartupCancellation();
            pauseCheckpoint(restore, cancelled);
            AgentSession.checkJvmRunning();
            if (!restore && (shutdown || cancelled.getAsBoolean()))
                throw new CancellationException("Startup preparation cancelled");
            progress();
            return System.nanoTime();
        }

        int slice(int remaining) {
            if (shutdown) return 1;
            int maximum = Math.min(maximumClassesPerBatch(), remaining);
            if (startup) return maximum;
            if (startingHint != null && startingHint.width() > maximum) startingHint = null;
            if (startingHint != null && freshAtSelection) {
                var hint = startingHint;
                startingHint = null;
                // Validate the main queue's width once on a fresh grant. Only local calls train this plan.
                if (hint.estimatedNanos() <= allowanceAtSelection) {
                    selectedHintWidth = hint.width();
                    return selectedHintWidth;
                }
            }
            return plan.size(maximum, limitAtSelection, freshAtSelection);
        }

        int retrySlice(int remaining) {
            if (startup) return slice(remaining);
            return plan.retryWidth(Math.min(maximumClassesPerBatch(), remaining), allowanceAtSelection, freshAtSelection);
        }

        void retransform(Instrumentation instance, Class<?>[] types) throws UnmodifiableClassException {
            synchronized (AgentWork.this) { serialTick = tickGrant; }
            serial.invoked = false;
            try {
                serial.invoke(instance, types);
            } finally {
                if (serial.invoked) {
                    synchronized (AgentWork.this) {
                        if (serial.start - heartbeat >= 0) serialTick = tickGrant;
                    }
                    peakInFlight = Math.max(1, peakInFlight);
                    record(serial, types.length, allowanceAtSelection, freshAtSelection);
                    if (!startup && serial.applied)
                        nativeFloor.serial(serial.end - serial.start);
                }
            }
        }

        ParallelGrant reserveParallel(int remaining) {
            synchronized (AgentWork.this) {
                if (pauseRequested) return null;
                long age = System.nanoTime() - heartbeat;
                if (selectedTick != tickGrant || age >= BOUNDARY_POST_FRESHNESS) {
                    parallelRejectStale++;
                    return null;
                }
                if (shutdown || recovering || parallelWatchdogRoom <= age) {
                    parallelRejectHealth++;
                    return null;
                }
                if (waveTick == tickGrant || serialTick == tickGrant) {
                    parallelRejectUsed++;
                    return null;
                }
                int limit = Math.min(remaining, maximumClassesPerBatch());
                if (limit < 2) return null;
                long available = Math.min(MAX_ADAPTIVE_SLICE_NANOS, allowance - spent);
                available = Math.min(available, parallelWatchdogRoom - BOUNDARY_POST_FRESHNESS);
                long probeMinimum = Math.max(1, Math.min(budget, MAX_ADAPTIVE_SLICE_NANOS) / 2);
                AgentParallelPlan.Choice choice = parallelPlan.choose(prepareThreads(), limit, available, probeMinimum, tickGrant,
                        plan.fittingWidth(limit, available));
                if (choice == null) {
                    if (parallelPlan.ready(tickGrant)) parallelRejectBudget++;
                    else parallelRejectCooldown++;
                    return null;
                }
                var grant = new ParallelGrant(tickGrant, available, choice);
                spent += grant.cost();
                waveTick = tickGrant;
                parallelReserved += grant.cost();
                maxParallelReservation = Math.max(maxParallelReservation, grant.cost());
                maxParallelClasses = Math.max(maxParallelClasses, choice.shape().classes());
                parallelPeakLanes = Math.max(parallelPeakLanes, grant.batches());
                if (choice.probe()) parallelProbes++;
                parallelWaves++;
                return grant;
            }
        }

        boolean beginParallel(ParallelGrant grant, BooleanSupplier cancelled) {
            synchronized (AgentWork.this) {
                long age = System.nanoTime() - heartbeat;
                return !AgentSession.jvmShuttingDown() && !cancelled.getAsBoolean() && !shutdown && !pauseRequested
                        && grant.tick() == tickGrant && age < BOUNDARY_POST_FRESHNESS
                        && parallelWatchdogRoom - age >= grant.cost() && grant.batches() <= prepareThreads()
                        && grant.choice().shape().classes() <= maximumClassesPerBatch();
            }
        }

        void finishParallel(ParallelGrant grant, List<NativeCall> calls, int changed) {
            long total = 0;
            long earliest = Long.MAX_VALUE;
            long latest = Long.MIN_VALUE;
            int applied = 0;
            int peak = 0;
            boolean fresh = freshAtSelection;
            for (int lane = 0; lane < calls.size(); lane++) {
                NativeCall call = calls.get(lane);
                if (!call.invoked) {
                    parallelExpired++;
                    continue;
                }
                long elapsed = call.end - call.start;
                parallelCalls++;
                earliest = Math.min(earliest, call.start);
                latest = Math.max(latest, call.end);
                total += elapsed;
                int width = grant.width(lane);
                parallelWidths[width]++;
                parallelAttemptedClasses += width;
                record(call, width, grant.available(), fresh);
                if (call.applied) {
                    applied++;
                    processed += width;
                    parallelAppliedClasses += width;
                }
                fresh = false;
                int simultaneous = 0;
                for (NativeCall other : calls) {
                    if (other.invoked && other.start - call.start <= 0 && other.end - call.start > 0) simultaneous++;
                }
                peak = Math.max(peak, simultaneous);
            }
            long wall = earliest == Long.MAX_VALUE ? 0 : latest - earliest;
            parallelAppliedOutputs += changed;
            peakInFlight = Math.max(peakInFlight, peak);
            if (peak > 1) overlappingWaves++;
            if (wall > grant.available()) parallelOverruns++;
            parallelApi += total;
            parallelWall += wall;
            maximumParallelWall = Math.max(maximumParallelWall, wall);
            sliceNanos += wall;
            long completedTick;
            synchronized (AgentWork.this) {
                completedTick = tickGrant;
                if (earliest == Long.MAX_VALUE && waveTick == grant.tick()) waveTick = Long.MIN_VALUE;
                if (grant.tick() == completedTick) {
                    spent += wall - grant.cost();
                    carryDebt(wall - grant.available());
                } else {
                    // A wave blocks the coordinator until completion. Intermediate
                    // grants expire normally; charge the wall span before the last
                    // grant against the originating grant, then charge only the tail.
                    long current = wall == 0 ? 0 : Math.max(0, latest - Math.max(earliest, heartbeat));
                    long earlierDebt = Math.max(0, wall - current - grant.available());
                    long currentDebt = Math.max(0, current - Math.max(0, allowance - spent));
                    spent += current;
                    carryDebt(earlierDebt + currentDebt);
                }
            }
            parallelPlan.observed(grant.choice(), completedTick, wall, applied == grant.batches(), peak > 1,
                    wall <= grant.available(), changed, System.nanoTime());
            if (grant.classes() == 2 && applied == 2 && peak == 2)
                nativeFloor.pair(wall, grant.available(), Math.min(budget, MAX_ADAPTIVE_SLICE_NANOS));
            progress();
        }

        private void record(NativeCall call, int count, long reservation, boolean fresh) {
            long elapsed = call.end - call.start;
            operations++;
            lastCallApplied = call.applied;
            lastApiNanos = elapsed;
            if (fresh) freshCalls++;
            if (!call.applied) {
                failedCalls++;
                failedApiNanos += elapsed;
                if (count == 1) failedSingleCalls++;
                if (MEASURE) {
                    failedBySize[count]++;
                    failedNanosBySize[count] += elapsed;
                }
            }
            largestBatch = Math.max(largestBatch, count);
            attemptedClasses += count;
            retransformNanos += elapsed;
            maximumCallNanos = Math.max(maximumCallNanos, elapsed);
            if (!startup && elapsed > reservation) overrunCalls++;
            operationsBySize[count]++;
            if (MEASURE) {
                nanosBySize[count] += elapsed;
                callbackNanosBySize[count] += call.callbackNanos;
                callbacks += call.callbacks;
                callbackOutputs += call.callbackOutputs;
            }
        }

        void after(long started, int attempted, boolean completed) {
            after(started, attempted, completed, true);
        }

        void skipped() { processed++; }

        void after(long started, int attempted, boolean completed, boolean learn) {
            long ended = System.nanoTime();
            if (!startup) charge(started, ended, allowanceAtSelection, budgetAtSelection);
            long elapsed = ended - started;
            sliceNanos += elapsed;
            if (!startup && learn && operations != callsAtSelection) {
                if (!lastCallApplied) plan.observed(attempted, lastApiNanos, allowanceAtSelection, false, freshAtSelection);
                else if (completed) plan.observed(attempted, elapsed, limitAtSelection, true, freshAtSelection);
            }
            // A terminally skipped singleton advances the queue. A failed group
            // will advance through its smaller retries.
            if (completed) processed += attempted;
        }

        void finish(String status) {
            boolean significant = reported || System.nanoTime() - started >= STAGE_SUMMARY_INTERVAL || !status.equals("done");
            if (significant) update(status);
            if (MEASURE || significant) log(status, System.nanoTime());
        }

        private void log(String status, long now) {
            var distribution = new StringBuilder();
            var laneWidths = new StringBuilder();
            var failures = new StringBuilder();
            var callbackTimes = new StringBuilder();
            long callbackTotal = 0;
            for (int size = 1; size <= MAX_CLASSES_PER_BATCH; size++) {
                if (parallelWidths[size] > 0) {
                    if (laneWidths.length() != 0) laneWidths.append(',');
                    laneWidths.append(size).append(':').append(parallelWidths[size]);
                }
                if (operationsBySize[size] == 0) continue;
                if (distribution.length() > 0) distribution.append(',');
                distribution.append(size).append(':').append(operationsBySize[size]);
                if (MEASURE) {
                    distribution.append(':').append(nanosBySize[size]);
                    if (callbackTimes.length() > 0) callbackTimes.append(',');
                    callbackTimes.append(size).append(':').append(callbackNanosBySize[size]);
                    callbackTotal += callbackNanosBySize[size];
                    if (failedBySize[size] > 0) {
                        if (failures.length() > 0) failures.append(',');
                        failures.append(size).append(':').append(failedBySize[size]).append(':').append(failedNanosBySize[size]);
                    }
                }
            }
            System.err.println("[TickSight] agent " + name + " " + status
                    + " classes=" + processed + "/" + total + " jvm_calls=" + operations
                    + " attempted_classes=" + attemptedClasses + " max_batch=" + largestBatch
                    + " jvm_ok=" + (operations - failedCalls) + " jvm_failed=" + failedCalls
                    + " failed_api_ns=" + failedApiNanos + " failed_single_calls=" + failedSingleCalls
                    + " fresh_calls=" + freshCalls + " tail_calls=" + (startup ? 0 : operations - freshCalls)
                    + (startup ? " startup_calls=" + operations : "") + " delayed_tails=" + delayedTails
                    + " retransform_ns=" + retransformNanos + " slice_ns=" + sliceNanos
                    + " wait_ns=" + (waitingNanos + (waitingSince == 0 ? 0 : now - waitingSince))
                    + " overrun_calls=" + overrunCalls + " max_call_ns=" + maximumCallNanos
                    + " peak_in_flight=" + peakInFlight + " parallel_waves=" + parallelWaves
                    + " parallel_calls=" + parallelCalls + " parallel_expired=" + parallelExpired
                    + " parallel_attempted_classes=" + parallelAttemptedClasses + " parallel_applied_classes=" + parallelAppliedClasses
                    + " parallel_applied_outputs=" + parallelAppliedOutputs + " parallel_lane_widths=" + laneWidths
                    + " parallel_max_classes=" + maxParallelClasses + " parallel_reserved_ns=" + parallelReserved
                    + " parallel_max_reservation_ns=" + maxParallelReservation + " parallel_api_ns=" + parallelApi
                    + " parallel_wall_ns=" + parallelWall + " parallel_max_wall_ns=" + maximumParallelWall
                    + " parallel_probe_waves=" + parallelProbes + " parallel_overlap_waves=" + overlappingWaves
                    + " parallel_serial_controls=" + serialControls
                    + " parallel_floor_stops=" + nativeFloor.stops + " parallel_floor_reopens=" + nativeFloor.reopens
                    + " parallel_peak_lanes=" + parallelPeakLanes + " parallel_overrun_waves=" + parallelOverruns
                    + " parallel_reject_stale=" + parallelRejectStale + " parallel_reject_health=" + parallelRejectHealth
                    + " parallel_reject_budget=" + parallelRejectBudget + " parallel_reject_cooldown=" + parallelRejectCooldown
                    + " parallel_reject_used=" + parallelRejectUsed
                    + (selectedHintWidth == 0 ? "" : " seed_selected_width=" + selectedHintWidth)
                    + (methodWorkers == null ? "" : methodWorkers.statistics())
                    + (MEASURE ? " batch_calls_ns=" : " batch_calls=") + distribution
                    + (MEASURE ? " failed_batch_calls_ns=" + failures + " own_callbacks=" + callbacks + " own_outputs=" + callbackOutputs
                            + " own_callback_ns=" + callbackTotal + " own_callback_ns_by_width=" + callbackTimes : "")
                    + " elapsed_ns=" + (now - started));
        }
    }
}
