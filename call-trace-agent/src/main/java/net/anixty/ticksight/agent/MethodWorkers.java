package net.anixty.ticksight.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.objectweb.asm.tree.MethodNode;

/** Bounded CPU work on actual JVM inputs, inside one ordinary batch. Only the callback commits. */
final class MethodWorkers {
    private static final int MIN_METHODS = 24;
    private static final int MIN_BYTES = 8192;
    private static final int MAX_BYTES = 512 * 1024;
    private static final long JOIN_NANOS = 2_000_000L;
    private final ThreadPoolExecutor pool;
    private int coolOff;
    private boolean drainingHelpers;
    long classes, bytes, helperMethods, helperChanges, service, wall, fallbacks;

    MethodWorkers(ThreadPoolExecutor pool) { this.pool = pool; }

    boolean eligible(int count, int length) {
        if (count < MIN_METHODS || length < MIN_BYTES || length > MAX_BYTES || pool.getCorePoolSize() < 2) return false;
        if (coolOff > 0) {
            coolOff--;
            return false;
        }
        return idle();
    }

    boolean idle() {
        if (drainingHelpers && pool.getActiveCount() == 0 && pool.getQueue().isEmpty()) drainingHelpers = false;
        return !drainingHelpers;
    }

    private record Part(CallTraceTransformer.Summary summary, int helperMethods, long service) { }

    CallTraceTransformer.Summary process(List<MethodNode> methods, CallTraceTransformer.Rewrite rewrite, int inputBytes) {
        int lanes = Math.min(pool.getCorePoolSize(), Math.max(2, methods.size() / 12));
        var futures = new ArrayList<FutureTask<Part>>(lanes - 1);
        long start = System.nanoTime();
        Thread coordinator = Thread.currentThread();
        try {
            for (int i = 1; i < lanes; i++) {
                int lane = i;
                var task = new FutureTask<>(() -> {
                    boolean helper = Thread.currentThread() != coordinator;
                    long began = helper ? System.nanoTime() : 0;
                    var result = rewrite.apply(methods, lane, lanes);
                    int count = helper ? (methods.size() - 1 - lane) / lanes + 1 : 0;
                    return new Part(result, count, helper ? System.nanoTime() - began : 0);
                });
                futures.add(task);
                pool.execute(task);
            }
            var summary = rewrite.apply(methods, 0, lanes);
            // Claim work that has not started yet. Never wait unboundedly for a
            // thread which might need a lock held across the JVM callback.
            for (var task : futures) task.run();
            long deadline = System.nanoTime() + JOIN_NANOS;
            int applied = 0, changed = 0;
            long helperTime = 0;
            for (var task : futures) {
                var part = task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                summary.merge(part.summary());
                applied += part.helperMethods();
                if (part.helperMethods() != 0) changed += part.summary().changedMethods;
                helperTime += part.service();
            }
            if (applied > 0) {
                classes++;
                bytes += inputBytes;
                helperMethods += applied;
                helperChanges += changed;
                service += helperTime;
            }
            return summary;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException timeout) {
            // One private tree may remain alive until a slow worker finishes.
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Error error) throw error;
            if (cause instanceof RuntimeException error) throw error;
            throw new IllegalStateException(cause);
        } finally {
            // cancel(false) leaves a running worker alone. None can publish any state.
            for (var task : futures) if (!task.isDone()) task.cancel(false);
            wall += System.nanoTime() - start;
        }
        drainingHelpers = true;
        fallbacks++;
        coolOff = 16;
        return null;
    }

    String statistics() {
        return " method_parallel_classes=" + classes + " method_worker_methods=" + helperMethods
                + " method_worker_changed=" + helperChanges + " method_parallel_input_bytes=" + bytes
                + " method_worker_service_ns=" + service + " method_parallel_wall_ns=" + wall
                + " method_parallel_fallbacks=" + fallbacks;
    }
}
