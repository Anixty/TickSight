package net.anixty.ticksight.agent;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Per-capture attribution for synchronous tick listeners and queued delegates. */
final class PhaseTrace {
    private static final int MAX_IDENTITIES = 512;
    private static final int MAX_RESOLUTIONS = 128;
    private static final int MAX_SAMPLES = 16;
    private static final long SAMPLE_THRESHOLD = 2_000_000L;
    private static final String BUS_GENERATOR = "net.neoforged.bus.EventListenerFactory$";
    private static final StackWalker WALKER = StackWalker.getInstance(
            java.util.Set.of(StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_HIDDEN_FRAMES));

    record Context(String phase, Name handler, String operation) {}
    record Slice(LocationRecorder.Point place, LocationRecorder.Point previousPlace, Context context,
                 LocationRecorder.Point caller, LocationRecorder.LogicalOwner owner,
                 LocationRecorder.ServiceGroup serviceGroup) {}

    static final class Name {
        final Class<?> delegate;
        final String fallback;
        final String expectedMethod;
        String method;
        boolean attempted;
        Name dispatchRoot;
        String label() { return method == null ? fallback : method; }
        List<String> sample = List.of();

        Name(Class<?> delegate, String fallback, String method, String expectedMethod) {
            this.delegate = delegate;
            this.fallback = fallback;
            this.method = method;
            this.expectedMethod = expectedMethod;
        }
    }

    private final IdentityHashMap<Object, Name> identities = new IdentityHashMap<>();
    private record ListenerKey(Class<?> listener, DispatchGate.RelayTarget callback, Name root) {}
    private final java.util.HashMap<ListenerKey, Name> listenerNames = new java.util.HashMap<>();
    private int resolutions;
    private int samples;
    private int overflow;

    int overflow() { return overflow; }
    void clear() { identities.clear(); listenerNames.clear(); }
    boolean canResolve(Context context) {
        Name name = context == null ? null : context.handler;
        return name != null && name.method == null && !name.attempted && resolutions < MAX_RESOLUTIONS;
    }

    static String phase(int kind) {
        return switch (kind) {
            case LocationRecorder.TASK -> "BETWEEN_TASKS";
            case LocationRecorder.LEVEL_PRE -> "LEVEL_PRE";
            case LocationRecorder.LEVEL_POST -> "LEVEL_POST";
            case LocationRecorder.SERVER_PRE -> "SERVER_PRE";
            case LocationRecorder.SERVER_POST -> "SERVER_POST";
            default -> null;
        };
    }

    static boolean dispatches(Context context, String operation, Object event, Object delegate, boolean taskScope) {
        if (context == null || delegate == null) return false;
        if (operation.equals("run")) {
            return taskScope
                    && !LocationSymbols.type(delegate.getClass().getName().replace('.', '/')).equals("net/minecraft/server/TickTask");
        }
        if (context.phase.equals("BETWEEN_TASKS") || event == null) return false;
        String type = event.getClass().getName();
        return switch (context.phase) {
            case "LEVEL_PRE" -> type.equals("net.neoforged.neoforge.event.tick.LevelTickEvent$Pre")
                    || type.equals("net.minecraftforge.event.TickEvent$LevelTickEvent");
            case "LEVEL_POST" -> type.equals("net.neoforged.neoforge.event.tick.LevelTickEvent$Post")
                    || type.equals("net.minecraftforge.event.TickEvent$LevelTickEvent");
            case "SERVER_PRE" -> type.equals("net.neoforged.neoforge.event.tick.ServerTickEvent$Pre")
                    || type.equals("net.minecraftforge.event.TickEvent$ServerTickEvent");
            case "SERVER_POST" -> type.equals("net.neoforged.neoforge.event.tick.ServerTickEvent$Post")
                    || type.equals("net.minecraftforge.event.TickEvent$ServerTickEvent");
            default -> false;
        };
    }

    Name name(Object receiver, String operation) {
        Class<?> type = receiver.getClass();
        String name = type.getName();
        boolean annotated = name.equals("net.neoforged.bus.SubscribeEventListener")
                || name.equals("net.minecraftforge.eventbus.ASMEventHandler");
        // Consumers expose their real delegate at their invocation, with no field traversal.
        if (operation.equals("invoke") && name.contains("ConsumerEventHandler")) return null;
        Object key = annotated ? receiver : type;
        Name cached = identities.get(key);
        if (cached != null) return cached;
        if (identities.size() + listenerNames.size() >= MAX_IDENTITIES) {
            if (overflow < Integer.MAX_VALUE) overflow++;
            return null;
        }
        String runtimeName = name.split("/", 2)[0];
        String expected = type.isHidden() && runtimeName.startsWith(BUS_GENERATOR)
                ? runtimeName.substring(BUS_GENERATOR.length()) : null;
        String fallback = !type.isHidden() ? name + "#" + operation : expected != null
                ? "NeoForge subscriber #" + expected + " (owner unresolved)"
                : type.getNestHost().getName().split("/", 2)[0] + " (unresolved delegate)";
        // These exact loader classes expose the declared subscriber, not its generated wrapper.
        String method = annotated ? receiver.toString() : type.isHidden() ? null : fallback;
        var result = new Name(type, fallback, method, expected);
        identities.put(key, result);
        return result;
    }

    Name listener(Object receiver, DispatchGate.RelayTarget callback, Name enclosing) {
        Class<?> type = receiver.getClass();
        Name root = enclosing.dispatchRoot == null ? enclosing : enclosing.dispatchRoot;
        var key = new ListenerKey(type, callback, root);
        Name known = listenerNames.get(key);
        if (known != null) return known;
        if (identities.size() + listenerNames.size() >= MAX_IDENTITIES) {
            if (overflow < Integer.MAX_VALUE) overflow++;
            return null;
        }
        String method = type.isHidden() ? null : type.getName() + "#" + callback.name() + callback.signature().toMethodDescriptorString();
        String fallback = method != null ? method : type.getNestHost().getName() + " (unresolved listener " + (listenerNames.size() + 1) + ")";
        Name result = new Name(type, fallback, method, null);
        result.dispatchRoot = root;
        listenerNames.put(key, result);
        return result;
    }

    void resolve(Name name) {
        if (name == null || name.method != null || name.attempted || resolutions >= MAX_RESOLUTIONS) return;
        name.attempted = true;
        resolutions++;
        name.method = WALKER.walk(stream -> {
            var frames = stream.limit(32).iterator();
            StackWalker.StackFrame preceding = null;
            while (frames.hasNext()) {
                var frame = frames.next();
                if (frame.getDeclaringClass() == name.delegate) {
                    if (preceding == null || name.expectedMethod != null && !name.expectedMethod.equals(preceding.getMethodName()))
                        return null;
                    return preceding.getClassName() + "#" + preceding.getMethodName() + preceding.getDescriptor();
                }
                // Generated NeoForge subscribers invoke the annotated body through
                // a method handle. Those synthetic bridge frames are not the owner.
                if (!frame.getDeclaringClass().isHidden() && !frame.getClassName().startsWith("java.lang.invoke.")
                        && !frame.getClassName().startsWith("jdk.internal.reflect.")) preceding = frame;
            }
            return null;
        });
    }

    boolean reserveSample(Name name, long elapsed, boolean located) {
        if (name == null || located || elapsed < SAMPLE_THRESHOLD || !name.sample.isEmpty() || samples >= MAX_SAMPLES) return false;
        samples++;
        return true;
    }

    void sample(Name name, StackTraceElement[] frames) {
        var stack = new ArrayList<String>(12);
        for (StackTraceElement frame : frames) {
            if (frame.getClassName().startsWith("net.anixty.ticksight.agent.")) continue;
            String method = frame.getClassName() + "#" + frame.getMethodName();
            if (name.method == null && frame.getMethodName().equals(name.expectedMethod)) name.method = method;
            stack.add(method);
            if (stack.size() == 12) break;
        }
        name.sample = List.copyOf(stack);
    }
}
