package net.anixty.ticksight.agent;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Resolve symbols outside transformer callbacks. An isolated loader can hide or shadow the bootstrap agent. */
final class AgentLinkage {
    static final int GATE = 1, DISPATCH = 2, CALLS = 4, LOCATIONS = 8, BOUNDARY = 16;
    private final Map<Module, Integer> visible = Collections.synchronizedMap(new WeakHashMap<>());

    void prepare(Module module) {
        if (visible.containsKey(module)) return;
        int mask = 0;
        Class<?>[] targets = {CaptureGate.class, DispatchGate.class, CallRecorder.class, LocationRecorder.class, TickCompletion.class};
        for (int i = 0; i < targets.length; i++) {
            Class<?> target = targets[i];
            try {
                // Instrumentation grants transformed named modules a read edge to the bootstrap
                // loader's unnamed module. Package exports and actual loader identity still matter.
                if (Class.forName(target.getName(), false, module.getClassLoader()) == target
                        && target.getModule().isExported(target.getPackageName(), module)) mask |= 1 << i;
            } catch (ClassNotFoundException | LinkageError | SecurityException unavailable) {
                // Other hooks in the same module can still be accessible.
            }
        }
        visible.put(module, mask);
    }

    boolean known(Module module) { return visible.containsKey(module); }

    boolean permits(Module module, int symbols) {
        return (visible.getOrDefault(module, 0) & symbols) == symbols;
    }
}
