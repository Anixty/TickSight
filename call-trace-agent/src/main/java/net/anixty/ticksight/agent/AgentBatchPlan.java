package net.anixty.ticksight.agent;

/**
 * Learns the wall cost of measured slices. A single class operation can have
 * almost the same fixed JVM cost as a small batch.
 */
final class AgentBatchPlan {
    private static final long MIN_MARGIN = 50_000L;
    private static final long MAX_FIXED_SLICE = 500_000_000L;
    private final long[] costs = new long[AgentWork.MAX_CLASSES_PER_BATCH + 1];
    private final long[] tailCosts = new long[costs.length];
    private final long[] provenCosts = new long[costs.length];
    private final byte[] trials = new byte[costs.length];
    private final int[] retryAfter = new int[costs.length];
    private final boolean locationsPreparation;
    private int preferred = 1;
    private int completedFreshGrants;
    private int consecutiveTails;

    AgentBatchPlan(boolean locationsPreparation) {
        this.locationsPreparation = locationsPreparation;
    }

    record WidthHint(int width, long estimatedNanos) {}

    WidthHint startingHint(int maximum, long available) {
        int width = fittingWidth(Math.min(preferred, maximum), available);
        return width > 1 ? new WidthHint(width, Math.max(costs[width], provenCosts[width])) : null;
    }

    private int nextWidth(int width, int maximum) {
        if (locationsPreparation && width >= 32 && width < 64)
            return Math.min(maximum, width < 48 ? 48 : 64);
        return Math.min(maximum, width * 2);
    }

    static int unmeasuredWidth(long available) {
        return (int) ((4 * available + MAX_FIXED_SLICE - 1) / MAX_FIXED_SLICE);
    }

    int retryWidth(int maximum, long allowance, boolean fresh) {
        int regular = size(maximum, allowance, fresh);
        // A prompt atomic failure supplies no timing for its good half. Try a bounded
        // group when no measured smaller operation already exhausts the grant.
        int cold = Math.min(maximum, unmeasuredWidth(allowance));
        for (int size = 1; size <= cold; size++)
            if (cost(size, fresh) > allowance) return regular;
        return Math.max(regular, cold);
    }

    int fittingWidth(int maximum, long available) {
        for (int size = maximum; size > 1; size--)
            if (trials[size] >= 2 && provenCosts[size] > 0 && Math.max(costs[size], provenCosts[size]) <= available)
                return size;
        return 1;
    }

    long minimumCost(int maximum) {
        long minimum = cost(1, false);
        for (int size = Math.min(preferred, maximum); size > 1; size--) {
            long estimate = cost(size, false);
            if (estimate > 0) minimum = Math.min(minimum, estimate);
        }
        return minimum;
    }

    long selectionLimit(long allowance, long fullAllowance, boolean fresh) {
        if (!fresh || trials[1] < 2 || costs[1] / 2 <= fullAllowance || allowance < fullAllowance)
            return allowance;
        return Math.max(allowance, Math.min(MAX_FIXED_SLICE, costs[1] + costs[1] / 4));
    }

    boolean deferTail(int maximum, long remaining, long grant) {
        if (maximum <= 1 || remaining <= 0) return false;
        int wide = Math.min(preferred, maximum);
        long wideCost = costs[wide];
        if (provenCosts[wide] > 0 && cost(wide, false) > remaining && wideCost <= grant) {
            int smaller = lowerMeasured(wide, remaining, false);
            long smallerCost = cost(smaller, false);
            // Spending almost the same pause on half the classes wastes the amortized JVM cost.
            if (smaller <= wide / 2 && smallerCost <= remaining && smallerCost >= wideCost - wideCost / 4)
                return true;
        }
        // A long JVM call may cross every tick boundary. Occasionally give the next
        // untouched grant to learning, even when a narrow batch fits every residual grant.
        int next = nextWidth(wide, maximum);
        int tailsBeforeLearning = trials[wide] < 2 ? 2 : 8;
        return consecutiveTails >= tailsBeforeLearning && wide == preferred && next > wide && canProbe(wide, next, grant);
    }

    int size(int maximum, long limit, boolean fresh) {
        int best = Math.min(preferred, maximum);
        // A smaller tail or lowered cap can borrow the last measurement for
        // its enclosing slice. Otherwise choose a size that has fitted before.
        long cost = cost(best, fresh);
        if (cost == 0) cost = cost(preferred, fresh);
        if (cost > limit && best > 1) {
            int smaller = lowerMeasured(best, limit, fresh);
            if (best == preferred && fresh) {
                preferred = smaller;
                return smaller;
            }
            best = smaller;
        }
        int next = nextWidth(best, maximum);
        if (fresh && best == preferred && next > best && completedFreshGrants >= retryAfter[next]
                && trials[best] >= (provenCosts[next] > 0 ? 1 : 2) && canProbe(best, next, limit)) {
            return next;
        }
        return best;
    }

    private boolean canProbe(int best, int next, long limit) {
        return best == 1 || prediction(best, next) <= limit || provenCosts[next] > 0 && provenCosts[next] <= limit;
    }

    private long cost(int size, boolean fresh) {
        return fresh ? costs[size] : Math.max(costs[size], tailCosts[size]);
    }

    private int lowerMeasured(int exclusive, long allowance, boolean fresh) {
        for (int size = exclusive - 1; size > 1; size--) {
            long estimate = cost(size, fresh);
            if (estimate > 0 && estimate <= allowance) return size;
        }
        return 1;
    }

    private long prediction(int size, int next) {
        long cost = costs[size];
        if (size == 1) {
            // The first two-class measurement is a bounded probe into the
            // unknown fixed cost. Larger probes must use measured marginal cost.
            return cost + Math.max(MIN_MARGIN, cost / 4);
        }
        int lower = lowerMeasured(size, Long.MAX_VALUE, true);
        long marginal = Math.max(MIN_MARGIN, (cost - costs[lower]) / (size - lower));
        return cost + marginal * (next - size);
    }

    void observed(int size, long elapsed, long allowedAtStart, boolean successful, boolean fresh) {
        // A promptly rejected batch is bisected locally. It provides no evidence
        // about the cost or usable width of the next batch of valid classes.
        if (!successful && elapsed <= allowedAtStart) return;
        if (!fresh) {
            if (successful) tailCosts[size] = elapsed;
            consecutiveTails = Math.min(8, consecutiveTails + 1);
            return;
        }
        consecutiveTails = 0;
        long prior = costs[size];
        if (successful) {
            tailCosts[size] = 0;
            // A new in-budget probe can invalidate an old over-budget estimate.
            // Retaining that estimate would immediately discard the proven width.
            costs[size] = prior == 0 || prior > allowedAtStart && elapsed <= allowedAtStart
                    ? elapsed : prior + (elapsed - prior) / (elapsed < prior ? 2 : 4);
        }
        if (elapsed > allowedAtStart && size > 1) {
            boolean previouslyFit = trials[size] >= 2 && provenCosts[size] > 0 && provenCosts[size] <= allowedAtStart;
            boolean repeatedOverrun = retryAfter[size] > 0 && trials[size] == 0;
            trials[size] = 0;
            preferred = Math.min(preferred, lowerMeasured(size, allowedAtStart, true));
            // Repeated expensive probes should be rare even if the single-class
            // cost dominates. A later run of fast calls can still reopen the width.
            int delay = previouslyFit && successful && elapsed - allowedAtStart <= allowedAtStart / 4
                    ? 2 : Math.max(repeatedOverrun || prior > allowedAtStart ? 32 : 8, size);
            // A failed wide probe must not block recovery of smaller, proven widths.
            retryAfter[size] = completedFreshGrants + delay;
            return;
        }
        if (!successful) return;
        if (trials[size] < 2) trials[size]++;
        if (elapsed <= allowedAtStart) {
            if (trials[size] >= 2) provenCosts[size] = costs[size];
            completedFreshGrants++;
        } else if (size == 1) {
            // A singleton can remain the only possible unit even above budget.
            completedFreshGrants++;
        }
        if (size > preferred) preferred = size;
    }
}
