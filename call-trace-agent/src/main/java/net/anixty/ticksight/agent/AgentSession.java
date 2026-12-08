package net.anixty.ticksight.agent;

import java.lang.instrument.Instrumentation;
import java.lang.instrument.ClassFileTransformer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.LockSupport;

/** Owns the sole transformer registered by TickSight. */
public final class AgentSession {
    private static final int DEFAULT_BATCH_SIZE = AgentWork.DEFAULT_CLASSES_PER_BATCH;
    private static final int LATE_BATCH_SIZE = 4;
    private static final int LATE_QUEUE_LIMIT = 8192;
    private static final int LOCATION_REFRESH_LIMIT = 2048;
    private static final long LATE_DEFINITION_TIMEOUT = 5_000_000_000L;
    private static final long FIRST_PUBLICATION_RETRY = 20_000_000L;
    private static final AtomicLong GENERATIONS = new AtomicLong();
    private static volatile Instrumentation instrumentation;
    private static volatile boolean jvmShuttingDown;
    // Public lifecycle operations are exclusive. JVM callbacks and batch
    // workers never acquire this lock or the AgentSession class monitor.
    private static final Object TRANSITIONS = new Object();
    private static AgentSession current;
    // Isolate previously rejected identities from healthy batches. Loader errors may be transient.
    private static final Set<Class<?>> rejectedSingletons = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    private enum Phase { INSTALL, RECORD, RESTORE }

    final long generation = GENERATIONS.incrementAndGet();
    final boolean instrumentCalls;
    final boolean instrumentLocations;
    private final AtomicInteger skippedMethods = new AtomicInteger();
    private final AtomicLong nextCallOwner = new AtomicLong();
    // Distinct class identities, including equal binary names from different loaders.
    // The bytecode carries only the number. The registry never keeps a loader alive.
    private final ClassValue<Long> callOwners = new ClassValue<>() {
        @Override protected Long computeValue(Class<?> type) { return nextCallOwner.incrementAndGet(); }
    };
    private final CallTraceTransformer transformer;
    private final ClassFileTransformer registeredTransformer;
    private final Set<Class<?>> changed = Collections.newSetFromMap(new WeakHashMap<>());
    private final Set<Class<?>> receiverTargets = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Class<?>> receiverReady = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Class<?>> preparedHierarchies = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private Class<?>[] contracts = new Class<?>[0];
    private static final int MAX_WARM_RECEIVER_TYPES = 256;
    private final Thread serverThread = Thread.currentThread();
    private volatile Set<Class<?>> warmReceiverTypes;
    private final Set<Class<?>> faceMemberOwners = ConcurrentHashMap.newKeySet();
    private final Object promotionLock = new Object();
    private boolean promoting;
    private final Set<Class<?>> receiverOnly = Collections.newSetFromMap(new WeakHashMap<>());
    private final Set<Class<?>> installed = Collections.newSetFromMap(new WeakHashMap<>());
    private final ThreadLocal<Batch> pending = new ThreadLocal<>();
    private final java.util.LinkedHashMap<Definition, LateDefinition> definitions = new java.util.LinkedHashMap<>();
    private Thread lateLoader;
    private boolean recordingWindow;
    private volatile boolean existingHooksOnly;
    private long capture;
    private long captureStarted;
    private long definitionRevision;
    private int lateObserved;
    private int lateInstrumented;
    private int lateOverflow;
    private int pendingOverflow;
    private int pendingAtCapture;
    private boolean lateDeferred;
    private volatile boolean accepting = true;
    private boolean registered;
    private volatile boolean cancelled;
    private volatile AgentWork work;
    private RetryHints preparingRetries;
    private TickCompletion tickCompletion;
    private volatile Phase phase = Phase.INSTALL;

    private record Definition(ClassLoader loader, String name) {
        @Override public int hashCode() { return 31 * System.identityHashCode(loader) + name.hashCode(); }
        @Override public boolean equals(Object other) {
            return other instanceof Definition key && loader == key.loader && name.equals(key.name);
        }
    }
    private record Batch(Set<Class<?>> changed, Set<Class<?>> checked, Set<Class<?>> receiverOnly,
                         Set<Class<?>> ready, List<String> hooks, Class<?>[] requested) {
        boolean includes(Class<?> type) {
            if (requested == null) return true;
            for (Class<?> candidate : requested) if (type == candidate) return true;
            return false;
        }
    }

    private static final class ParallelInstall {
        final Class<?>[] types;
        final AgentWork.NativeCall call = new AgentWork.NativeCall();
        Future<?> future;
        Batch batch;
        Throwable rejected;

        ParallelInstall(Class<?>[] types) { this.types = types; }
    }
    private record LateDefinition(long observed, long capture, boolean receiver) {}
    private record ReadyDefinition(Class<?> type, Definition key, LateDefinition stamp) {}
    private record QueueProgress(BooleanSupplier stopped, java.util.function.Consumer<List<Class<?>>> settled) {
        void check() {
            if (stopped.getAsBoolean()) throw new CancellationException("TickSight installation cancelled");
        }
        void finish(List<Class<?>> classes) {
            if (settled != null) settled.accept(classes);
        }
    }
    private final QueueProgress preparation = new QueueProgress(() -> cancelled, null);
    public record LateClasses(int observed, int instrumented, int overflow, int pendingAtStart, boolean deferred) {}

    AgentSession(boolean instrumentCalls, boolean instrumentLocations, long memoryLimit) {
        this.instrumentCalls = instrumentCalls;
        this.instrumentLocations = instrumentLocations;
        transformer = new CallTraceTransformer(this);
        registeredTransformer = AgentWork.measured(transformer);
    }

    long callOwner(Class<?> type) { return callOwners.get(type); }

    void skippedMethods(int count) { if (count != 0) skippedMethods.addAndGet(count); }
    int skippedMethods() { return skippedMethods.get(); }

    public static synchronized void initialize(Instrumentation instance) {
        if (instrumentation == null) instrumentation = instance;
    }

    static void beginJvmShutdown() { jvmShuttingDown = true; }

    static boolean jvmShuttingDown() { return jvmShuttingDown; }

    Runnable restoration() { return () -> restore(this); }

    static void checkJvmRunning() {
        if (jvmShuttingDown) throw new CancellationException("The TickSight JVM is shutting down");
    }

    static Class<?>[] loadedClasses() {
        Instrumentation instance = instrumentation;
        if (instance == null) throw new IllegalStateException("The TickSight agent is unavailable");
        return instance.getAllLoadedClasses();
    }

    static boolean supported() {
        return instrumentation != null && instrumentation.isRetransformClassesSupported();
    }

    // The bootstrap agent cannot link against a Mixin class defined by a game loader.
    // Mixin represents a prohibited direct reference with an Error outside LinkageError.
    static void propagateUnlessClassLoadRejection(Error error) {
        if (!(error instanceof VirtualMachineError) && !(error instanceof ThreadDeath)) {
            for (Class<?> type = error.getClass(); type != Error.class; type = type.getSuperclass()) {
                if (type.getName().equals("org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError")) return;
            }
        }
        throw error;
    }

    static void retransform(Instrumentation instance, AgentWork.Stage stage, Class<?>... types) throws java.lang.instrument.UnmodifiableClassException {
        try {
            if (stage == null) {
                checkJvmRunning();
                instance.retransformClasses(types);
            }
            else stage.retransform(instance, types);
        } catch (Error error) {
            propagateUnlessClassLoadRejection(error);
            throw new IllegalStateException("Class loader rejected a type during retransformation: " + error, error);
        }
    }

    static void install(AgentSession session, Class<?> anchor, AgentWork work) {
        synchronized (TRANSITIONS) { installSession(session, anchor, work); }
    }

    static void installAtStartup(AgentSession session, Class<?> anchor, AgentWork work, BooleanSupplier stopping) {
        synchronized (TRANSITIONS) {
            if (current != null) throw new IllegalStateException("Another TickSight agent recording is active");
            work.runAtStartup(stopping, () -> installSession(session, anchor, work));
        }
    }

    private static void installSession(AgentSession session, Class<?> anchor, AgentWork work) {
        checkJvmRunning();
        if (!supported()) throw new IllegalStateException("Class retransformation is unavailable");
        if (current != null && current.phase == Phase.RESTORE) restore(current);
        if (current != null) throw new IllegalStateException("Another TickSight agent recording is active");
        current = session;
        session.work = work;
        AgentWork.Stage stage = null;
        try {
            session.checkCancelled();
            CaptureGate.deactivate();
            session.transformer.limitTo(anchor);
            session.preparingRetries = new RetryHints(work == null ? null : work.cacheDirectory());
            if (work != null && work.dedicatedServer()) session.transformer.dedicatedServer();
            if (work != null && session.instrumentLocations && !session.instrumentCalls)
                session.transformer.readIndexes(work.cacheDirectory());
            if (work != null && work.needsBoundary()) {
                session.transformer.linkage.prepare(anchor.getModule());
                if (!session.transformer.linkage.permits(anchor.getModule(), AgentLinkage.BOUNDARY))
                    throw new IllegalStateException("Server class loader cannot link TickSight tick completion");
                session.tickCompletion = new TickCompletion(anchor, work, session.generation);
                var boundaryStage = work.new Stage("install", 1);
                try {
                    session.tickCompletion.install(instrumentation, boundaryStage, () -> session.cancelled);
                } catch (CancellationException cancelled) {
                    if (!jvmShuttingDown) boundaryStage.finish("cancelled");
                    throw cancelled;
                } catch (Exception | LinkageError | InternalError failed) {
                    boundaryStage.finish("failed");
                    throw new IllegalStateException("Could not instrument server tick completion", failed);
                }
            }
            session.checkCancelled();
            instrumentation.addTransformer(session.registeredTransformer, true);
            session.registered = true;
            var classes = new ArrayList<Class<?>>();
            var retries = new ArrayList<Class<?>>();
            session.checkCancelled();
            int unmodifiable = 0;
            int schemaExcluded = 0;
            int unknown = 0;
            int deferred = 0;
            int directCandidates = 0;
            Class<?>[] loaded = instrumentation.getAllLoadedClasses();
            boolean onlyLocations = session.instrumentLocations && !session.instrumentCalls;
            boolean onlyCalls = session.instrumentCalls && !session.instrumentLocations;
            boolean checkCalls = onlyCalls && CallsSchema.available();
            int callsExcluded = 0, callsUnknown = 0, diskRetries = 0;
            Set<Class<?>> priorRejections;
            synchronized (rejectedSingletons) {
                priorRejections = Set.copyOf(rejectedSingletons);
            }
            long selectionStart = System.nanoTime();
            long sliceStart = selectionStart;
            BooleanSupplier stopped = () -> session.cancelled;
            session.contracts = onlyLocations && work != null ? work.locationContracts() : new Class<?>[0];
            if (session.contracts.length != 0) {
                for (Class<?> type : loaded) {
                    session.checkCancelled();
                    for (Class<?> contract : session.contracts) {
                        if (contract.isAssignableFrom(type)) {
                            addReceiverOwners(type, session.receiverTargets);
                            break;
                        }
                    }
                }
            }
            for (Class<?> type : loaded) {
                if (onlyLocations && work != null) sliceStart = work.paceSelection(sliceStart, stopped);
                session.checkCancelled();
                if (!session.transformer.eligible(type)) continue;
                session.transformer.linkage.prepare(type.getModule());
                // Typed receiver owners must reach the byte matcher anyway. Resolving
                // every parameter on these classes first can load unrelated mod APIs.
                boolean receiver = onlyLocations && session.receiverEnabled(type);
                var match = session.transformer.publishedLocations(type);
                if (match == CallTraceTransformer.Match.EMPTY) {
                    schemaExcluded++;
                    continue;
                }
                if (match == CallTraceTransformer.Match.RECEIVER_ONLY) {
                    deferred++;
                    continue;
                }
                if (!instrumentation.isModifiableClass(type)) {
                    unmodifiable++;
                    continue;
                }
                if (match == CallTraceTransformer.Match.UNKNOWN) unknown++;
                if (receiver) directCandidates++;
                if (onlyCalls && type.isInterface()) {
                    if (checkCalls && work != null) sliceStart = work.paceSelection(sliceStart, stopped);
                    var callMatch = checkCalls ? CallsSchema.match(type) : CallsSchema.Match.UNKNOWN;
                    if (callMatch == CallsSchema.Match.EMPTY) {
                        callsExcluded++;
                        continue;
                    }
                    if (callMatch == CallsSchema.Match.UNKNOWN) callsUnknown++;
                }
                if (session.transformer.essential(type)) classes.add(type);
                else if (session.preparingRetries.contains(type)) {
                    retries.add(type);
                    diskRetries++;
                } else if (priorRejections.contains(type)) retries.add(type);
                else classes.add(type);
            }
            if (session.instrumentLocations && !session.instrumentCalls) {
                List<List<Class<?>>> byPriority = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
                for (Class<?> type : classes)
                    byPriority.get(session.transformer.priority(type, session.receiverEnabled(type))).add(type);
                classes.clear();
                byPriority.forEach(classes::addAll);
                System.err.println("[TickSight] locations prepare enumerated=" + loaded.length
                        + " preexcluded=" + (loaded.length - classes.size() - retries.size() - unmodifiable)
                        + " schema_excluded=" + schemaExcluded + " receiver_deferred=" + deferred + " unknown=" + unknown
                        + " schema_hint_hits=" + session.transformer.schemaHintHits()
                        + " schema_hints_learned=" + session.transformer.schemaHintsLearned()
                        + " queued_to_jvm=" + (classes.size() + retries.size()) + " retry_group=" + retries.size()
                        + " disk_retry_group=" + diskRetries + " direct_receiver_candidates=" + directCandidates + " unmodifiable=" + unmodifiable
                        + " selection_ms=" + (System.nanoTime() - selectionStart) / 1_000_000);
            } else if (onlyCalls) {
                System.err.println("[TickSight] calls prepare enumerated=" + loaded.length
                        + " calls_preexcluded=" + callsExcluded + " unknown_interfaces=" + callsUnknown
                        + " initialized_interface_check=" + checkCalls + " retry_group=" + retries.size() + " disk_retry_group=" + diskRetries
                        + " unmodifiable=" + unmodifiable + " queued_to_jvm=" + (classes.size() + retries.size())
                        + " selection_ms=" + (System.nanoTime() - selectionStart) / 1_000_000);
            }
            if (work == null) {
                var batch = new ArrayList<Class<?>>(DEFAULT_BATCH_SIZE);
                for (Class<?> type : classes) {
                    batch.add(type);
                    if (batch.size() == DEFAULT_BATCH_SIZE) session.apply(batch);
                }
                if (!batch.isEmpty()) session.apply(batch);
                session.retryIndividually(retries, null, session.preparation);
            } else {
                Set<Class<?>> unique = Collections.newSetFromMap(new IdentityHashMap<>());
                classes.removeIf(type -> !unique.add(type));
                retries.removeIf(type -> !unique.add(type));
                int total = classes.size() + retries.size();
                stage = onlyLocations ? work.locationsInstallStage(total, null) : work.new Stage("install", total);
                try {
                    if (onlyLocations) {
                        session.warmReceiverTypes = ConcurrentHashMap.newKeySet();
                        CaptureGate.warmReceivers(session);
                    }
                    session.prepareHealthyQueue(classes, stage, session.preparation);
                    session.retryIndividually(retries, stage, session.preparation);
                } finally {
                    if (onlyLocations) CaptureGate.deactivate();
                }
                if (onlyLocations) session.prepareObservedReceivers(work, stage);
            }
            session.checkCancelled();
            if (session.instrumentLocations && !session.transformer.hasHook(LocationRecorder.SERVER_TICK))
                throw new IllegalStateException("TickSight could not find this runtime's server tick method");
            if (session.instrumentLocations) session.refreshDefinitions(() -> session.cancelled, onlyLocations ? stage : null);
            session.checkCancelled();
            session.phase = Phase.RECORD;
            if (work != null) work.transition(false);
            if (stage != null) stage.finish("done");
            if (session.instrumentLocations && !session.instrumentCalls) session.reportInstalled();
        } catch (RuntimeException | Error failure) {
            if (jvmShuttingDown) throw failure;
            if (stage != null) stage.finish(failure instanceof CancellationException ? "cancelled" : "failed");
            if (!(failure instanceof CancellationException)) {
                System.err.println("[TickSight] Agent installation failed; restoring changed classes");
                failure.printStackTrace(System.err);
            }
            boolean interrupted = Thread.interrupted();
            try {
                restore(session);
            } catch (RuntimeException | Error rollback) {
                failure.addSuppressed(rollback);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            throw failure;
        } finally {
            if (session.preparingRetries != null) {
                session.preparingRetries.save();
                session.preparingRetries = null;
            }
            session.warmReceiverTypes = null;
            session.faceMemberOwners.clear();
            session.transformer.flushCache();
        }
    }

    void observeWarmReceiver(Object result, long generation, long ignoredCapture, int kind) {
        if (generation != this.generation || result == null || cancelled || Thread.currentThread() != serverThread) return;
        // Legacy LazyOptional can resolve for many non-spatial callers. Its first
        // proven spatial bind during recording still promotes the concrete handler.
        if (kind != LocationRecorder.CAPABILITY && kind != LocationRecorder.CACHED_CAPABILITY) return;
        Set<Class<?>> observed = warmReceiverTypes;
        if (observed == null || observed.size() >= MAX_WARM_RECEIVER_TYPES) return;
        Class<?> type = result.getClass();
        if (!observed.contains(type)) observed.add(type);
    }

    void observeFaceMemberOwner(Class<?> type) {
        if (warmReceiverTypes != null && faceMemberOwners.size() < MAX_WARM_RECEIVER_TYPES)
            faceMemberOwners.add(type);
    }

    private void prepareObservedReceivers(AgentWork work, AgentWork.Stage mainQueue) {
        // Detach before taking the snapshot. A return already in flight can safely
        // miss this optional warmup; recording still promotes at the actual first bind.
        Set<Class<?>> observed = warmReceiverTypes;
        warmReceiverTypes = null;
        // Resolve just the verified member types after the JVM transformer has returned.
        // Their interface implementations can be inherited from a superclass.
        for (Class<?> parent : faceMemberOwners) {
            for (var member : OwnedFaceMembers.members(parent, generation)) {
                if (observed.size() < MAX_WARM_RECEIVER_TYPES) observed.add(member.type());
            }
        }
        faceMemberOwners.clear();
        var owners = new java.util.LinkedHashSet<Class<?>>();
        for (Class<?> type : observed) addReceiverOwners(type, owners);
        owners.removeIf(owner -> receiverReady.contains(owner) || !transformer.eligible(owner)
                || transformer.knownEmpty(owner) || !instrumentation.isModifiableClass(owner));
        for (Class<?> owner : owners) transformer.linkage.prepare(owner.getModule());
        System.err.println("[TickSight] locations warm receiver_types=" + observed.size() + " queued_owners=" + owners.size());
        if (owners.isEmpty()) return;
        checkCancelled();
        receiverTargets.addAll(owners);
        var stage = work.locationsInstallStage(owners.size(), mainQueue);
        prepareQueue(new ArrayList<>(owners), stage, preparation);
        stage.finish("done");
    }

    private synchronized void reportInstalled() {
        System.err.println("[TickSight] locations prepared changed=" + changed.size()
                + " receiver_only=" + receiverOnly.size());
    }

    CallTraceTransformer transformer() { return transformer; }
    void cancelInstall() {
        cancelled = true;
        AgentWork schedule = work;
        if (schedule != null) schedule.resume();
    }

    private void checkCancelled() {
        checkJvmRunning();
        if (work != null) work.checkStartupCancellation();
        if (work != null && work.isPauseRequested()) work.pauseCheckpoint(false, preparation.stopped());
        if (cancelled) throw new CancellationException("TickSight session cancelled while installing");
    }

    private int batchCeiling() {
        AgentWork schedule = work;
        return schedule == null ? DEFAULT_BATCH_SIZE : schedule.maximumClassesPerBatch();
    }

    private void apply(List<Class<?>> batch) {
        for (int offset = 0; offset < batch.size();) {
            checkCancelled();
            int count = Math.min(batchCeiling(), batch.size() - offset);
            List<Class<?>> slice = batch.subList(offset, offset + count);
            try {
                installClasses(null, slice.toArray(Class<?>[]::new));
            } catch (Exception | LinkageError | InternalError error) {
                // JVM batches are atomic. Retry individually to keep valid classes instrumented.
                for (Class<?> type : slice) {
                    checkCancelled();
                    try {
                        installClasses(null, type);
                    } catch (Exception | LinkageError | InternalError failed) {
                        if (transformer.essential(type))
                            throw new IllegalStateException("Could not instrument the server tick method", failed);
                        transformer.skippedClass(describe(type), failed);
                    }
                }
            }
            offset += count;
        }
        batch.clear();
        // Other threads can make progress between JVM retransformation safepoints.
        LockSupport.parkNanos(500_000);
    }

    private void process(List<Class<?>> classes, AgentWork.Stage stage, boolean restoring) {
        process(classes, stage, restoring, true, preparation);
    }

    private void process(List<Class<?>> classes, AgentWork.Stage stage, boolean restoring, boolean learn, QueueProgress progress) {
        for (int offset = 0; offset < classes.size(); ) {
            int remaining = classes.size() - offset;
            if (!restoring) progress.check();
            long started = stage == null ? 0 : stage.before(restoring, progress.stopped(), remaining);
            int count = stage == null ? Math.min(batchCeiling(), remaining)
                    : learn || restoring ? stage.slice(remaining) : stage.retrySlice(remaining);
            processSlice(classes.subList(offset, offset + count), stage, restoring, started, learn, progress);
            offset += count;
        }
    }

    private void prepareQueue(List<Class<?>> classes, AgentWork.Stage stage, QueueProgress progress) {
        var suspects = new ArrayList<Class<?>>();
        classes.removeIf(type -> {
            if (transformer.essential(type) || !(rejectedSingletons.contains(type)
                    || preparingRetries != null && preparingRetries.contains(type))) return false;
            suspects.add(type);
            return true;
        });
        prepareHealthyQueue(classes, stage, progress);
        retryIndividually(suspects, stage, progress);
    }

    private void retryIndividually(List<Class<?>> suspects, AgentWork.Stage stage, QueueProgress progress) {
        for (Class<?> type : suspects) process(List.of(type), stage, false, false, progress);
    }

    private void prepareHealthyQueue(List<Class<?>> classes, AgentWork.Stage stage, QueueProgress progress) {
        if (stage == null || classes.size() <= 1) {
            process(classes, stage, false, true, progress);
            return;
        }
        int maxThreads = Math.min(AgentWork.MAX_PREPARE_THREADS, classes.size());
        int threads = Math.min(work.prepareThreads(), maxThreads);
        var sequence = new AtomicInteger();
        var workers = new ThreadPoolExecutor(threads, maxThreads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), action -> {
            Thread thread = new Thread(action, "TickSight prepare batch " + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            if (threads > 1) workers.prestartAllCoreThreads();
            var methodWorkers = new MethodWorkers(workers);
            stage.methodWorkers = methodWorkers;
            var pendingClasses = new ArrayDeque<>(classes);
            while (!pendingClasses.isEmpty()) {
                int remaining = pendingClasses.size();
                AgentWork.InstallStep step = methodWorkers.idle() ? stage.beforeParallel(progress.stopped(), remaining)
                        : new AgentWork.InstallStep(stage.before(false, progress.stopped(), remaining), null);
                AgentWork.ParallelGrant grant = step.grant();
                // The count may change while waiting for a tick. Lanes recheck their grant before entering the JVM.
                int wanted = Math.min(work.prepareThreads(), maxThreads);
                if (grant != null) wanted = Math.max(wanted, grant.batches());
                if (workers.getCorePoolSize() != wanted) workers.setCorePoolSize(wanted);
                int width = grant == null ? stage.slice(remaining) : grant.classes();
                var slice = new ArrayList<Class<?>>(width);
                for (int i = 0; i < width; i++) slice.add(pendingClasses.removeFirst());
                if (grant == null) {
                    transformer.withMethodWorkers(methodWorkers,
                            () -> processSlice(slice, stage, false, step.started(), true, progress));
                    stage.afterSerialStep(width);
                } else {
                    processWave(slice, pendingClasses, stage, grant, workers, progress);
                }
            }
        } finally {
            workers.shutdown();
        }
    }

    private void processWave(List<Class<?>> classes, ArrayDeque<Class<?>> pendingClasses, AgentWork.Stage stage,
                             AgentWork.ParallelGrant grant, ExecutorService workers, QueueProgress progress) {
        var jobs = new ArrayList<ParallelInstall>(grant.batches());
        int start = 0;
        for (int lane = 0; lane < grant.batches(); lane++) {
            int end = start + grant.width(lane);
            Class<?>[] types = classes.subList(start, end).toArray(Class<?>[]::new);
            start = end;
            if (instrumentCalls) for (Class<?> type : types) callOwner(type);
            jobs.add(new ParallelInstall(types));
        }
        Throwable failure = null;
        var startTogether = new CountDownLatch(1);
        try {
            for (ParallelInstall job : jobs) {
                job.future = workers.submit(() -> {
                    startTogether.await();
                    try {
                        job.batch = transformBatch(stage, job.call, grant, job.types, progress.stopped());
                    } catch (Exception | LinkageError | InternalError rejected) {
                        job.rejected = rejected;
                    }
                    return null;
                });
            }
        } catch (RuntimeException | Error submissionFailure) {
            failure = submissionFailure;
        } finally {
            startTogether.countDown();
        }
        boolean interrupted = false;
        for (ParallelInstall job : jobs) {
            if (job.future == null) continue;
            while (true) {
                checkJvmRunning();
                try {
                    job.future.get(50, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException pending) {
                    // A dedicated shutdown can abandon the daemon pool; live transitions must drain it.
                } catch (InterruptedException stop) {
                    interrupted = true;
                } catch (ExecutionException crash) {
                    if (failure == null) failure = crash.getCause();
                    else if (failure != crash.getCause()) failure.addSuppressed(crash.getCause());
                    break;
                }
            }
        }
        checkJvmRunning();
        // Account for every successful JVM output before a failed job or live
        // cancellation can start restoration. Workers never commit session state.
        synchronized (this) {
            for (ParallelInstall job : jobs) if (job.batch != null) changed.addAll(job.batch.changed());
        }
        int outputs = 0;
        try {
            for (ParallelInstall job : jobs) {
                if (job.batch != null) {
                    publishBatch(job.batch, job.types);
                    progress.finish(java.util.Arrays.asList(job.types));
                    outputs += job.batch.changed().size();
                }
            }
        } finally {
            stage.finishParallel(grant, jobs.stream().map(job -> job.call).toList(), outputs);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            if (failure == null) failure = new IllegalStateException("Interrupted while preparing TickSight classes");
        }
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException error) throw error;
        if (failure != null) throw new IllegalStateException("TickSight preparation worker failed", failure);
        progress.check();
        // Expiry occurs before the native call. Return only those identities to the head,
        // preserving priority; the next grant can repartition them with fresh work.
        for (int lane = jobs.size() - 1; lane >= 0; lane--) {
            ParallelInstall job = jobs.get(lane);
            if (job.batch == null && job.rejected == null)
                for (int i = job.types.length - 1; i >= 0; i--) pendingClasses.addFirst(job.types[i]);
        }
        for (ParallelInstall job : jobs) {
            if (job.rejected == null) continue;
            List<Class<?>> slice = java.util.Arrays.asList(job.types);
            if (slice.size() == 1) {
                Class<?> type = slice.get(0);
                rejectSingleton(type);
                if (transformer.essential(type))
                    throw new IllegalStateException("Could not instrument the server tick method", job.rejected);
                transformer.skippedClass(describe(type), job.rejected);
                stage.skipped();
                progress.finish(slice);
            } else {
                splitSlice(slice, stage, false, progress);
            }
        }
    }

    private void processSlice(List<Class<?>> slice, AgentWork.Stage stage, boolean restoring, long started, boolean learn,
                              QueueProgress progress) {
        int count = slice.size();
        if (count == 1) {
            processOne(slice.get(0), stage, restoring, started, learn);
            progress.finish(slice);
            return;
        }
        boolean applied = false;
        try {
            Class<?>[] types = slice.toArray(Class<?>[]::new);
            if (restoring) {
                retransform(instrumentation, stage, types);
                changed.removeAll(slice);
            } else {
                installClasses(stage, types);
            }
            applied = true;
        } catch (Exception | LinkageError | InternalError error) {
            checkJvmRunning();
            // A JVM batch succeeds or fails atomically. Bisect to isolate the
            // failing class while preserving the amortized cost of valid groups.
        } finally {
            if (stage != null) stage.after(started, count, applied, learn);
        }
        if (applied) progress.finish(slice);
        else splitSlice(slice, stage, restoring, progress);
    }

    private void splitSlice(List<Class<?>> slice, AgentWork.Stage stage, boolean restoring, QueueProgress progress) {
        int count = slice.size();
        int middle = count / 2;
        process(slice.subList(0, middle), stage, restoring, false, progress);
        process(slice.subList(middle, count), stage, restoring, false, progress);
    }

    private void processOne(Class<?> type, AgentWork.Stage stage, boolean restoring, long started, boolean learn) {
        try {
            if (restoring) removeOne(type, stage);
            else installClasses(stage, type);
        } catch (Exception | LinkageError | InternalError failed) {
            checkJvmRunning();
            if (transformer.essential(type)) throw new IllegalStateException("Could not instrument the server tick method", failed);
            transformer.skippedClass(describe(type), failed);
        } finally {
            if (stage != null) stage.after(started, 1, true, learn);
        }
    }

    // A JVM definition callback can hold a class-linkage lock, even for a bootstrap class.
    boolean accepting() { return accepting && !cancelled && !jvmShuttingDown; }

    private void installClasses(AgentWork.Stage stage, Class<?>... types) throws java.lang.instrument.UnmodifiableClassException {
        Batch batch;
        try {
            batch = transformBatch(stage, null, null, types, null);
        } catch (java.lang.instrument.UnmodifiableClassException | RuntimeException | LinkageError | InternalError rejected) {
            if (!jvmShuttingDown && types.length == 1) rejectSingleton(types[0]);
            throw rejected;
        }
        publishBatch(batch, types);
        if (stage != null) stage.serialOutputs(types, batch.changed());
    }

    private Batch transformBatch(AgentWork.Stage stage, AgentWork.NativeCall call,
                                 AgentWork.ParallelGrant grant, Class<?>[] types, BooleanSupplier stopped)
            throws java.lang.instrument.UnmodifiableClassException {
        Set<Class<?>> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Class<?>> checked = instrumentLocations && !instrumentCalls
                ? Collections.newSetFromMap(new IdentityHashMap<>()) : Set.of();
        Set<Class<?>> receivers = instrumentLocations && !instrumentCalls
                ? Collections.newSetFromMap(new IdentityHashMap<>()) : Set.of();
        Set<Class<?>> ready = instrumentLocations && !instrumentCalls
                ? Collections.newSetFromMap(new IdentityHashMap<>()) : Set.of();
        var batch = new Batch(candidates, checked, receivers, ready, new ArrayList<>(), call == null ? null : types);
        pending.set(batch);
        try {
            if (call == null) {
                retransform(instrumentation, stage, types);
            } else {
                if (!stage.beginParallel(grant, stopped)) return null;
                try {
                    call.invoke(instrumentation, types);
                } catch (Error error) {
                    propagateUnlessClassLoadRejection(error);
                    throw new IllegalStateException("Class loader rejected a type during retransformation: " + error, error);
                }
            }
            return batch;
        } finally {
            pending.remove();
        }
    }

    private void rejectSingleton(Class<?> type) {
        rejectedSingletons.add(type);
        if (preparingRetries != null) preparingRetries.rejected(type);
    }

    private void publishBatch(Batch batch, Class<?>[] types) {
        // Keep rollback membership even if a retry hint or hook publication fails.
        synchronized (this) {
            changed.addAll(batch.changed());
            transformer.commitHooks(batch.hooks());
            receiverOnly.removeAll(batch.changed());
            receiverOnly.addAll(batch.receiverOnly());
            installed.addAll(batch.checked());
            receiverReady.addAll(batch.ready());
        }
        if (!rejectedSingletons.isEmpty()) rejectedSingletons.removeAll(java.util.Arrays.asList(types));
        if (preparingRetries != null) preparingRetries.accepted(types);
    }

    private static void addReceiverOwners(Class<?> type, Set<Class<?>> owners) {
        if (type == null || type.getClassLoader() == null || !owners.add(type)) return;
        addReceiverOwners(type.getSuperclass(), owners);
        for (Class<?> parent : type.getInterfaces()) addReceiverOwners(parent, owners);
    }

    boolean receiverEnabled(Class<?> type) {
        return !instrumentCalls && receiverTargets.contains(type);
    }

    enum Promotion { READY, PARTIAL, BUDGET, STOPPED, FAILED }

    Promotion promoteReceiver(Class<?> runtimeType, long spentNanos, long deadline, BooleanSupplier active, boolean allowNewHooks) {
        if (instrumentCalls && allowNewHooks || preparedHierarchies.contains(runtimeType)) return Promotion.READY;
        synchronized (promotionLock) {
            Promotion result = installReceiver(runtimeType, spentNanos, deadline, active, allowNewHooks);
            if (result == Promotion.READY) preparedHierarchies.add(runtimeType);
            return result;
        }
    }

    private Promotion installReceiver(Class<?> runtimeType, long spentNanos, long deadline, BooleanSupplier active, boolean allowNewHooks) {
        if (promoting || !accepting() || phase != Phase.RECORD) return Promotion.FAILED;
        var owners = new java.util.LinkedHashSet<Class<?>>();
        addReceiverOwners(runtimeType, owners);
        var needed = new ArrayList<Class<?>>();
        Promotion coverage = Promotion.READY;
        for (Class<?> owner : owners) {
            if (!transformer.receiverInScope(owner) || receiverReady.contains(owner) || transformer.knownEmpty(owner)) continue;
            if (!allowNewHooks) {
                if (instrumentCalls) {
                    synchronized (this) { if (changed.contains(owner)) continue; }
                }
                if (!owner.isHidden() && instrumentation.isModifiableClass(owner)) {
                    var key = new Definition(owner.getClassLoader(), owner.getName());
                    synchronized (this) { queueDefinition(key, true); }
                }
                coverage = Promotion.PARTIAL;
                continue;
            }
            // This path can run inside the recorder. Never execute a foreign loader here.
            if (transformer.inaccessible(owner) || !transformer.linkage.known(owner.getModule())) {
                transformer.skipLinkage(owner);
                coverage = Promotion.PARTIAL;
                continue;
            }
            if (owner.isHidden() || !instrumentation.isModifiableClass(owner)) {
                coverage = Promotion.PARTIAL;
                continue;
            }
            needed.add(owner);
        }
        if (needed.isEmpty()) return coverage;
        receiverTargets.addAll(needed);
        promoting = true;
        try {
            long started = System.nanoTime();
            for (int offset = 0; offset < needed.size(); ) {
                int end = Math.min(needed.size(), offset + batchCeiling());
                Class<?>[] batch = needed.subList(offset, end).toArray(Class<?>[]::new);
                long now = System.nanoTime();
                if (!active.getAsBoolean() || !accepting() || now - deadline >= 0) return Promotion.STOPPED;
                if (work != null && spentNanos + (now - started) >= work.budgetNanos()) return Promotion.BUDGET;
                installClasses(null, batch);
                offset = end;
            }
            for (Class<?> owner : needed) {
                if (transformer.inaccessible(owner)) coverage = Promotion.PARTIAL;
                else if (!receiverReady.contains(owner)) return Promotion.FAILED;
            }
            return coverage;
        } catch (Exception | LinkageError | InternalError failed) {
            transformer.skippedClass(describe(runtimeType), failed);
            return Promotion.FAILED;
        } finally {
            promoting = false;
        }
    }

    synchronized void observeDefinition(ClassLoader loader, String name) {
        queueDefinition(new Definition(loader, name.replace('/', '.')), false);
    }

    boolean deferUnhookedRedefinition(Class<?> type) {
        if (!existingHooksOnly) return false;
        synchronized (this) {
            if (!existingHooksOnly || changed.contains(type)) return false;
            installed.remove(type);
            receiverReady.remove(type);
            transformer.forgetPublishedSchema(type);
            queueDefinition(new Definition(type.getClassLoader(), type.getName()), false);
            return true;
        }
    }

    // A deferred receiver role becomes active only in a later refresh.
    private void queueDefinition(Definition key, boolean receiver) {
        if (!accepting()) return;
        var prior = definitions.get(key);
        if (prior != null) {
            if (receiver && !prior.receiver()) definitions.put(key, new LateDefinition(prior.observed(), prior.capture(), true));
            return;
        }
        if (definitions.size() >= LATE_QUEUE_LIMIT) {
            if (recordingWindow && lateOverflow < Integer.MAX_VALUE) lateOverflow++;
            if (pendingOverflow < Integer.MAX_VALUE) pendingOverflow++;
            var oldest = definitions.values().iterator();
            if (!instrumentCalls || recordingWindow && lateDeferred
                    || System.nanoTime() - oldest.next().observed() < LATE_DEFINITION_TIMEOUT) return;
            oldest.remove();
        }
        definitions.put(key, new LateDefinition(System.nanoTime(), recordingWindow ? capture : 0, receiver));
        definitionRevision++;
        if (recordingWindow) lateObserved++;
        notifyAll();
    }

    synchronized void recordingWindow(boolean active) {
        recordingWindow(active, true);
    }

    synchronized void recordingWindow(boolean active, boolean processLate) {
        recordingWindow(active, processLate, false);
    }

    synchronized void recordingWindow(boolean active, boolean processLate, boolean existingOnly) {
        if (active) checkJvmRunning();
        if (recordingWindow && !active && !lateDeferred && !definitions.isEmpty()) {
            long now = System.nanoTime();
            long unresolved = definitions.values().stream().filter(definition ->
                    now - Math.max(captureStarted, definition.observed()) >= LATE_DEFINITION_TIMEOUT).count();
            if (unresolved > 0) System.err.println("[TickSight] calls capture ended with " + unresolved
                    + " late definitions still unpublished or unprocessed after 5 seconds");
        }
        recordingWindow = active;
        existingHooksOnly = active && existingOnly;
        if (active) {
            capture++;
            captureStarted = System.nanoTime();
            lateObserved = 0;
            lateInstrumented = 0;
            lateDeferred = !processLate;
            pendingAtCapture = definitions.size();
            lateOverflow = pendingOverflow;
            if (processLate) startLateLoader();
        }
        notifyAll();
    }
    synchronized LateClasses lateClasses() {
        return new LateClasses(lateObserved, lateInstrumented, lateOverflow, pendingAtCapture, lateDeferred);
    }

    synchronized boolean hasPendingDefinitions() { return !definitions.isEmpty(); }

    static void refreshPending(AgentSession session, BooleanSupplier cancelled) {
        synchronized (TRANSITIONS) { refreshPreparedSession(session, cancelled); }
    }

    private static void refreshPreparedSession(AgentSession session, BooleanSupplier cancelled) {
        checkJvmRunning();
        synchronized (session) {
            if (current != session || session.phase != Phase.RECORD || session.recordingWindow)
                throw new IllegalStateException("Refresh requires an idle prepared session");
        }
        if (!session.hasPendingDefinitions()) return;
        if (session.work != null) session.work.transition(true);
        try {
            session.refreshDefinitions(cancelled, null, LATE_QUEUE_LIMIT);
        } finally {
            session.transformer.flushCache();
            if (session.work != null) session.work.transition(false);
        }
    }

    void refreshDefinitions(BooleanSupplier cancelled) {
        refreshDefinitions(cancelled, null);
    }

    private void refreshDefinitions(BooleanSupplier cancelled, AgentWork.Stage mainQueue) {
        refreshDefinitions(cancelled, mainQueue, LOCATION_REFRESH_LIMIT);
    }

    private void refreshDefinitions(BooleanSupplier cancelled, AgentWork.Stage mainQueue, int limit) {
        List<ReadyDefinition> ready = takeReadyDefinitions(limit, cancelled);
        if (ready.isEmpty()) return;
        // This single concrete-class snapshot is bounded. Definitions arriving
        // later are left for another explicit capture, never scanned continuously.
        AgentWork.Stage stage = null;
        if (mainQueue != null) stage = work.locationsInstallStage(ready.size(), mainQueue);
        else if (work != null) stage = work.new Stage("install", ready.size());
        prepareDefinitions(ready, stage, () -> this.cancelled || cancelled.getAsBoolean(), false);
        if (stage != null) stage.finish("done");
    }

    private List<ReadyDefinition> takeReadyDefinitions(int limit, BooleanSupplier stopped) {
        var namesByLoader = new IdentityHashMap<ClassLoader, HashMap<String, LateDefinition>>();
        synchronized (this) {
            definitions.forEach((key, stamp) -> namesByLoader.computeIfAbsent(key.loader(), ignored -> new HashMap<>())
                    .put(key.name(), stamp));
        }
        var result = new ArrayList<ReadyDefinition>();
        if (namesByLoader.isEmpty()) return result;
        var published = new ArrayList<ReadyDefinition>();
        var additionalOwners = new java.util.LinkedHashSet<Class<?>>();
        long sliceStart = System.nanoTime();
        for (Class<?> type : instrumentation.getAllLoadedClasses()) {
            ClassLoader loader = type.getClassLoader();
            var names = namesByLoader.get(loader);
            if (names == null) continue;
            String name = type.getName();
            LateDefinition stamp = names.get(name);
            if (stamp == null) continue;
            var key = new Definition(loader, name);
            published.add(new ReadyDefinition(type, key, stamp));
            if (stamp.receiver()) additionalOwners.add(type);
            for (Class<?> contract : contracts) {
                if (!contract.isAssignableFrom(type)) continue;
                addReceiverOwners(type, additionalOwners);
                break;
            }
        }
        // The implementation may inherit an already-loaded class or default method.
        // Keep each newly required owner in the real queue so cancellation is retryable.
        synchronized (this) {
            receiverTargets.addAll(additionalOwners);
            for (Class<?> owner : additionalOwners) {
                if (receiverReady.contains(owner) || !transformer.eligible(owner)) continue;
                var key = new Definition(owner.getClassLoader(), owner.getName());
                if (definitions.containsKey(key)) continue;
                var stamp = new LateDefinition(0, 0, true);
                definitions.put(key, stamp);
                published.add(new ReadyDefinition(owner, key, stamp));
            }
        }
        for (ReadyDefinition definition : published) {
            Class<?> type = definition.type();
            var key = definition.key();
            var stamp = definition.stamp();
            if (stopped.getAsBoolean()) throw new CancellationException("TickSight installation cancelled");
            if (work != null && instrumentLocations && !instrumentCalls) sliceStart = work.paceSelection(sliceStart, stopped);
            synchronized (this) {
                if (!accepting || definitions.get(key) != stamp) continue;
                boolean complete = receiverEnabled(type) ? receiverReady.contains(type) : changed.contains(type) || installed.contains(type);
                if (complete || !instrumentation.isModifiableClass(type)
                        || !transformer.eligible(type)) {
                    definitions.remove(key);
                    continue;
                }
            }
            var match = transformer.publishedLocations(type);
            transformer.linkage.prepare(type.getModule());
            if (match == CallTraceTransformer.Match.EMPTY
                    || instrumentCalls && !instrumentLocations && CallsSchema.match(type) == CallsSchema.Match.EMPTY
                    || match == CallTraceTransformer.Match.RECEIVER_ONLY && !receiverEnabled(type)) {
                synchronized (this) { definitions.remove(key, stamp); }
                continue;
            }
            result.add(definition);
            if (result.size() == limit) break;
        }
        return result;
    }

    private void prepareDefinitions(List<ReadyDefinition> ready, AgentWork.Stage stage, BooleanSupplier stopped, boolean record) {
        var stamps = new IdentityHashMap<Class<?>, ReadyDefinition>();
        var classes = new ArrayList<Class<?>>(ready.size());
        for (ReadyDefinition definition : ready) {
            if (stamps.putIfAbsent(definition.type(), definition) == null) classes.add(definition.type());
        }
        prepareQueue(classes, stage, new QueueProgress(stopped, settled -> completeDefinitions(settled, stamps, record)));
    }

    private synchronized void completeDefinitions(List<Class<?>> classes, Map<Class<?>, ReadyDefinition> stamps, boolean record) {
        for (Class<?> type : classes) {
            ReadyDefinition definition = stamps.get(type);
            if (definitions.get(definition.key()) != definition.stamp()) continue;
            definitions.remove(definition.key());
            if (record && recordingWindow && definition.stamp().capture() == capture && changed.contains(definition.type()))
                lateInstrumented++;
        }
    }

    private synchronized boolean lateRecording() { return accepting() && recordingWindow; }

    void checked(Class<?> type, boolean ready) {
        Batch batch = pendingBatch(type);
        if (batch != null) {
            batch.checked().add(type);
            if (ready) batch.ready().add(type);
        }
    }

    void acceptHooks(Class<?> type, List<String> hooks) {
        Batch batch = pendingBatch(type);
        if (batch == null) transformer.commitHooks(hooks);
        else batch.hooks().addAll(hooks);
    }

    byte[] changed(Class<?> type, byte[] transformed, boolean receiver) {
        Batch batch = pendingBatch(type);
        if (batch != null) {
            if (!accepting()) return null;
            batch.changed().add(type);
            if (receiver) batch.receiverOnly().add(type);
        } else {
            synchronized (this) {
                if (!accepting()) return null;
                changed.add(type);
                if (receiver) receiverOnly.add(type);
                else receiverOnly.remove(type);
            }
        }
        return transformed;
    }

    private Batch pendingBatch(Class<?> type) {
        Batch batch = pending.get();
        return batch != null && batch.includes(type) ? batch : null;
    }

    private void startLateLoader() {
        lateLoader = new Thread(this::loadLateClasses, "TickSight late classes");
        lateLoader.setDaemon(true);
        lateLoader.start();
    }

    private synchronized boolean waitForDefinitions() throws InterruptedException {
        while (lateRecording() && definitions.isEmpty()) wait();
        return lateRecording();
    }

    private synchronized void awaitPublication(long revision, long delay) throws InterruptedException {
        long start = System.nanoTime();
        while (lateRecording() && !definitions.isEmpty()) {
            long remaining = (revision == definitionRevision ? delay : FIRST_PUBLICATION_RETRY) - (System.nanoTime() - start);
            if (remaining <= 0) break;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
    }

    private static long loadedCount() {
        try {
            return java.lang.management.ManagementFactory.getClassLoadingMXBean().getTotalLoadedClassCount();
        } catch (RuntimeException | LinkageError unavailable) {
            return -1;
        }
    }

    private void loadLateClasses() {
        try {
            long previousCount = -1;
            long revision = -1;
            long retry = FIRST_PUBLICATION_RETRY;
            while (waitForDefinitions()) {
                boolean newDefinitions;
                synchronized (this) {
                    newDefinitions = revision != definitionRevision;
                    if (newDefinitions) retry = FIRST_PUBLICATION_RETRY;
                    revision = definitionRevision;
                }
                // A load callback runs before publication and may be followed by rejection.
                // Without a new published class there is no reason to copy the JVM's class inventory.
                long count = loadedCount();
                List<ReadyDefinition> ready = newDefinitions || count < 0 || count != previousCount
                        ? takeReadyDefinitions(LATE_QUEUE_LIMIT, () -> !lateRecording()) : List.of();
                previousCount = count;
                for (int i = 0; i < ready.size(); ) {
                    if (!lateRecording()) return;
                    int end = Math.min(ready.size(), i + Math.min(LATE_BATCH_SIZE, batchCeiling()));
                    List<ReadyDefinition> portion = ready.subList(i, end);
                    prepareDefinitions(portion, null, () -> !lateRecording(), true);
                    synchronized (this) {
                        if (!lateRecording()) return;
                        if (end < ready.size()) wait(20);
                    }
                    i = end;
                }
                // Keep slow definitions eligible. A new definition wakes this wait immediately;
                // an unresolved one alone backs off to a cheap counter check every five seconds.
                retry = ready.isEmpty() ? Math.min(LATE_DEFINITION_TIMEOUT, retry * 2) : FIRST_PUBLICATION_RETRY;
                awaitPublication(revision, retry);
            }
        } catch (CancellationException ignored) {
            // A recording ended between late batches.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError | InternalError error) {
            transformer.skippedClass("late definitions", error);
        }
    }

    static void restore(AgentSession session) {
        if (jvmShuttingDown) return;
        try {
            restoreRunningSession(session);
        } catch (CancellationException stopped) {
            if (!jvmShuttingDown) throw stopped;
        }
    }

    private static void restoreRunningSession(AgentSession session) {
        synchronized (TRANSITIONS) {
            if (session == null || current != session) return;
            try {
                restoreSession(session);
            } finally {
                if (session.work != null) session.work.transition(false);
            }
        }
    }

    private static void restoreSession(AgentSession session) {
        if (jvmShuttingDown || session == null || current != session) return;
        session.phase = Phase.RESTORE;
        if (session.work != null) {
            session.work.transition(true);
            session.work.pauseCheckpoint(true, session.preparation.stopped());
        }
        synchronized (session) {
            session.accepting = false;
            session.definitions.clear();
            session.installed.clear();
            session.notifyAll();
        }
        // An in-flight receiver promotion commits its successful JVM outputs
        // before restoration snapshots the exact changed classes.
        synchronized (session.promotionLock) {
            if (session.registered) {
                if (!instrumentation.removeTransformer(session.registeredTransformer))
                    throw new IllegalStateException("TickSight could not unregister its transformer");
                session.registered = false;
            }
            session.receiverTargets.clear();
            session.receiverReady.clear();
            session.preparedHierarchies.clear();
        }

        session.finishCapture();
        checkJvmRunning();
        session.transformer.flushCache();

        if (session.work == null) {
            var batch = new ArrayList<Class<?>>(DEFAULT_BATCH_SIZE);
            for (Class<?> type : List.copyOf(session.changed)) {
                checkJvmRunning();
                batch.add(type);
                if (batch.size() == DEFAULT_BATCH_SIZE) session.remove(batch);
            }
            if (!batch.isEmpty()) session.remove(batch);
        } else {
            if (session.tickCompletion != null && !session.tickCompletion.needsRestore())
                session.restoreTickCompletion(null);
            var remaining = new ArrayList<>(session.changed);
            if (session.tickCompletion != null) remaining.remove(session.tickCompletion.serverClass());
            var stage = session.work.new Stage("restore", remaining.size() + (session.tickCompletion == null ? 0 : 1));
            session.process(remaining, stage, true);
            if (session.tickCompletion != null) session.restoreTickCompletion(stage);
            stage.finish(session.changed.isEmpty() ? "done" : "failed");
        }
        checkJvmRunning();
        if (!session.changed.isEmpty()) {
            throw new IllegalStateException("TickSight restoration incomplete: " + session.changed.size()
                    + " classes");
        }
        current = null;
    }

    void finishCapture() {
        if (jvmShuttingDown) return;
        Thread worker;
        synchronized (this) { worker = lateLoader; }
        if (worker == null) return;
        try {
            while (!jvmShuttingDown && worker.isAlive()) worker.join(50);
            if (jvmShuttingDown) return;
            synchronized (this) { if (lateLoader == worker) lateLoader = null; }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping late class instrumentation", interrupted);
        }
    }

    private void restoreTickCompletion(AgentWork.Stage stage) {
        long started = stage == null ? 0 : stage.before(true, () -> false);
        try {
            tickCompletion.restore(instrumentation, stage);
            if (stage != null) changed.remove(tickCompletion.serverClass());
            tickCompletion = null;
        } catch (Exception | LinkageError | InternalError failed) {
            checkJvmRunning();
            if (stage != null) stage.finish("failed");
            throw new IllegalStateException("Could not restore server tick completion", failed);
        } finally {
            if (stage != null) stage.after(started, 1, true);
            work.boundaryRemoved();
        }
    }

    private void remove(List<Class<?>> batch) {
        try {
            retransform(instrumentation, null, batch.toArray(Class<?>[]::new));
            changed.removeAll(batch);
        } catch (Exception | LinkageError error) {
            checkJvmRunning();
            for (Class<?> type : batch) {
                removeOne(type, null);
            }
        }
        batch.clear();
        LockSupport.parkNanos(500_000);
    }

    private void removeOne(Class<?> type, AgentWork.Stage stage) {
        try {
            if (!instrumentation.isModifiableClass(type)) throw new IllegalStateException("Class is no longer modifiable");
            retransform(instrumentation, stage, type);
            changed.remove(type);
        } catch (Exception | LinkageError | InternalError failed) {
            checkJvmRunning();
            System.err.println("[TickSight] Could not restore " + describe(type) + ": " + failed);
        }
    }

    private static String describe(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return type.getName() + " [loader=" + (loader == null ? "bootstrap"
                : loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader))) + "]";
    }
}
