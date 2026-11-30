package net.anixty.ticksight.agent;

import fixture.ticksight.PrepareTargets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Run in a separate JVM with the packaged standalone -javaagent. */
public final class AgentPrepareRuntimeProof {
    private static final List<String> EXPECTED_TREE = List.of(
            "-1:root=1", "0:Root.run(I)I=1", "1:Branch.run(I)I=1", "2:Leaf.run(I)I=1",
            "2:Tail.run(I)I=1", "4:End.run(I)I=1", "1:Repeated.run(I)I=2", "6:End.run(I)I=2");

    public static void main(String[] args) throws Exception {
        int workers = Integer.parseInt(args[0]);
        require(CallRecorder.class.getClassLoader() == null && CallRecorder.isInstalled(), "packaged bootstrap agent unavailable");
        PrepareTargets.classes(); // All class identities must already be visible before either install.
        AgentWork work = new AgentWork(TimeUnit.MILLISECONDS.toNanos(500), (stage, status, count, total) -> { },
                null, () -> 2, false, null, () -> new Class<?>[0], workers);
        var prepared = new PreparedAgent(true, false, 32L << 20);
        runWithTicks(() -> prepared.install(null, work), work);

        var recorder = new CallRecorder(TimeUnit.SECONDS.toNanos(2), -1,
                TimeUnit.SECONDS.toNanos(3), 32L << 20, 0);
        recorder.use(prepared);
        recorder.activate();
        for (int tick = 1; tick <= 2; tick++) {
            recorder.beginServerTick(tick);
            require(recorder.beginTarget(17, tick), "fixture target could not start");
            int value = 6 + tick;
            require(PrepareTargets.Root.run(value) == 5 * value + 21, "instrumented result changed");
            recorder.endTarget();
            recorder.endServerTick();
        }
        recorder.freeze();
        prepared.finishCapture();
        CallRecorder.Result report = recorder.result();
        Map<Integer, List<CallRecorder.Tick>> targets = report.targets();
        require(targets.size() == 1 && targets.containsKey(17), "unexpected target set " + targets.keySet());
        List<CallRecorder.Tick> ticks = targets.get(17);
        require(ticks.size() == 2 && !recorder.hasExceededLimit(), "recording stopped early");
        long totalNanos = 0;
        for (int i = 0; i < ticks.size(); i++) {
            CallRecorder.Tick tick = ticks.get(i);
            require(tick.number() == i + 1, "tick ordinal mismatch");
            var tree = new ArrayList<String>();
            for (CallRecorder.Call call : tick.calls()) {
                var method = call.method() < 0 ? null : report.methods().get(call.method());
                String name = method == null ? "root"
                        : method.className().substring(method.className().lastIndexOf('$') + 1)
                          + "." + method.name() + method.descriptor();
                tree.add(call.parent() + ":" + name + "=" + call.count());
                require(call.elapsedNanos() >= 0 && call.untracedCalls() == 0 && call.untracedNanos() == 0,
                        "bad timing or truncated path for " + name);
                if (call.parent() < 0) totalNanos += call.elapsedNanos();
            }
            require(tree.equals(EXPECTED_TREE), "unexpected complete call tree: " + tree);
        }
        require(totalNanos > 0, "the fixture did not register actual elapsed time");
        runWithTicks(prepared::restore, work);
        System.out.println("TREE " + EXPECTED_TREE + " ticks=2");
        System.out.println("REAL workers=" + workers + " positive_elapsed_ns=" + totalNanos
                + " skipped_classes=" + report.skippedClasses() + " skipped_methods=" + report.skippedMethods());
    }

    private static void runWithTicks(Runnable action, AgentWork work) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try { action.run(); }
            catch (Throwable error) { failure.set(error); }
        }, "fixture-server-side-transition");
        worker.setDaemon(true);
        worker.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (worker.isAlive() && System.nanoTime() < until) {
            work.tickWithoutDebt();
            worker.join(3);
        }
        require(!worker.isAlive() && failure.get() == null, "runtime transition failed: " + failure.get());
    }

    private static void require(boolean ready, String message) {
        if (!ready) throw new AssertionError(message);
    }
}
