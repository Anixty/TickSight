package net.anixty.ticksight.agent;

/** Learns the wall time of an entire concurrent wave independently of serial call timings. */
final class AgentParallelPlan {
    private static final long MIN_MARGIN = 50_000L;
    private static final int RECHECK_WAVES = 16;

    // Shared by the install, warm receiver and pre-capture queues of this work.
    // A narrow residual grant is not a measurement of the full-grant floor.
    static final class Floor {
        private int misses;
        private long fullGrant;
        private int fastCalls;
        int stops;
        int reopens;

        boolean suppressed() { return fullGrant != 0; }

        void pair(long wall, long available, long full) {
            if (wall <= available) {
                misses = 0;
                return;
            }
            if (available < full - full / 10 || wall <= full) return;
            if (++misses >= 3 && !suppressed()) {
                fullGrant = full;
                fastCalls = 0;
                stops++;
            }
        }

        void serial(long wall) {
            if (!suppressed()) return;
            // Several successful ordinary batches have become much cheaper than
            // either half of the rejected pair. Test this new regime once.
            fastCalls = wall <= fullGrant / 4 ? fastCalls + 1 : 0;
            if (fastCalls >= 4) {
                fullGrant = 0;
                misses = 2;
                reopens++;
            }
        }
    }

    record Shape(int classes, int lanes) {
        int width(int lane) { return classes / lanes + (lane < classes % lanes ? 1 : 0); }
    }

    record Choice(Shape shape, long reservation, boolean probe) { }

    private Shape learned;
    private long learnedWall;
    private Shape trial;
    private long trialWall;
    private long firstFinished;
    private long trialPeriod;
    private int trialOutputs;
    private int controlTarget;
    private int controlClasses;
    private int controlOutputs;
    private long controlStarted;
    private long learnedPeriod;
    private int learnedOutputs;
    private int uses;
    private Shape recovery;
    private long retryAfter = Long.MIN_VALUE;

    boolean ready(long tick) { return learned != null || tick >= retryAfter; }

    Choice choose(int threads, int limit, long available, long probeMinimum, long tick, int fittedSerialWidth) {
        if (controlling() || threads < 2 || limit < 2 || available <= 0) return null;
        long provenCost = padded(learnedWall);
        boolean learnedFits = learned != null && learned.lanes() <= threads && learned.classes() <= limit && provenCost <= available;
        // Periodically compare the current shape again as the queue's class mix changes.
        // A cold grant buys up to four classes per worker at the maximum budget.
        // Even at small budgets useful lanes start together; their shared volume grows on evidence.
        int coldWidth = AgentBatchPlan.unmeasuredWidth(available);
        int volume = Math.min(limit, Math.max(fittedSerialWidth, threads * coldWidth));
        int lanes = Math.min(threads, volume);
        if (recovery != null) {
            volume = Math.min(recovery.classes(), limit);
            lanes = Math.min(threads, Math.min(recovery.lanes(), volume));
        } else if (learnedFits) {
            volume = Math.min(limit, 2 * learned.classes());
            lanes = Math.min(threads, volume);
        }
        Shape next = new Shape(volume, lanes);
        if (learnedFits && uses >= RECHECK_WAVES) next = learned;
        else if (learnedFits && next.equals(learned)) next = null;
        if (next != null && tick >= retryAfter && available >= probeMinimum) {
            // The entire wave shares one reservation, including experiments.
            return new Choice(next, available, true);
        }
        return learnedFits ? new Choice(learned, provenCost, false) : null;
    }

    void observed(Choice choice, long tick, long elapsed, boolean succeeded, boolean overlapped, boolean fits,
                  int outputs, long finished) {
        if (!fits) {
            backOff(choice.shape(), tick, true);
            return;
        }
        if (!succeeded) {
            // A revoked grant or a rejected definition gives no throughput sample for
            // the whole partition. Keep the worker count and discard the incomplete trial.
            incomplete(tick);
            return;
        }
        if (!overlapped) {
            backOff(choice.shape(), tick, false);
            return;
        }
        if (!choice.probe()) {
            learnedWall += (elapsed - learnedWall) / (elapsed > learnedWall ? 2 : 4);
            uses++;
            interruptTrial();
            return;
        }
        if (!choice.shape().equals(trial)) {
            trial = choice.shape();
            trialWall = elapsed;
            firstFinished = finished;
            return;
        }
        trialWall = Math.max(trialWall, elapsed);
        // Completion to completion includes waiting for the next grant after a wave.
        trialPeriod = finished - firstFinished;
        trialOutputs = outputs;
        controlTarget = trial.classes();
        controlStarted = 0;
    }

    void interruptTrial() {
        trial = null;
        controlTarget = 0;
        controlClasses = 0;
        controlOutputs = 0;
    }

    boolean controlling() { return controlTarget != 0; }

    private void incomplete(long tick) {
        interruptTrial();
        retryAfter = Math.max(retryAfter, tick + 1);
    }

    void serialControl(int count, int outputs, boolean valid, long finished, long tick) {
        if (!valid) {
            incomplete(tick);
            return;
        }
        // Finish ordinary serial slices at their natural width, even when a single batch
        // exceeds a whole wave. Capping a serial sample at two would hide JVM amortization.
        controlClasses += count;
        controlOutputs += outputs;
        if (controlClasses < controlTarget) return;
        if (controlStarted == 0) {
            // The first serial group absorbs the wait imposed by the preceding wave.
            controlStarted = finished;
            controlClasses = 0;
            controlOutputs = 0;
            return;
        }
        long serialPeriod = finished - controlStarted;
        // Adjacent cohorts have different identities. Require a visible gain to switch,
        // but give an established shape headroom for variation when rechecking it.
        int parallelCount = trial.classes();
        boolean rechecking = trial.equals(learned);
        if (!competitive(trialPeriod, parallelCount, trialOutputs, serialPeriod, controlClasses, controlOutputs,
                rechecking ? 1.25 : 0.90)
                || learned != null && !rechecking && !competitive(trialPeriod, parallelCount, trialOutputs,
                        learnedPeriod, learned.classes(), learnedOutputs, 0.90)) {
            backOff(trial, tick, false);
            return;
        }
        learned = trial;
        learnedWall = trialWall;
        learnedPeriod = trialPeriod;
        learnedOutputs = trialOutputs;
        uses = 0;
        interruptTrial();
        recovery = null;
        retryAfter = tick;
    }

    private static boolean competitive(long elapsed, int count, int outputs, long baseline,
                                       int inputs, int changed, double factor) {
        int candidateDensity = outputs * inputs;
        int baselineDensity = changed * count;
        return Math.max(candidateDensity, baselineDensity) <= 2 * Math.min(candidateDensity, baselineDensity)
                && (double) elapsed / count <= factor * baseline / inputs
                && (outputs == 0 || (double) elapsed / outputs <= factor * baseline / changed);
    }

    private void backOff(Shape rejected, long tick, boolean overran) {
        if (rejected.equals(learned)) learned = null;
        interruptTrial();
        int lanes = Math.max(2, (rejected.lanes() + 1) / 2);
        if (overran) {
            recovery = new Shape(Math.max(lanes, (rejected.classes() + 1) / 2), lanes);
            if (learned != null && (learned.classes() > recovery.classes() || learned.lanes() > recovery.lanes()))
                learned = null;
        } else if (learned == null) {
            // Compare a different partition of the same useful volume after a real loss.
            // An earlier wall-time rejection remains a ceiling until a reduced wave fits.
            recovery = new Shape(rejected.classes(), lanes);
        }
        // The next few grants can service serial work while paying any measured debt.
        // An unrepresentative class or a revoked lane never parks useful workers for minutes.
        retryAfter = tick + (overran && rejected.classes() > 2 ? 4 : 8);
    }

    private static long padded(long estimate) {
        return estimate + Math.max(MIN_MARGIN, estimate / 4);
    }
}
