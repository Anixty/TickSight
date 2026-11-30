package net.anixty.ticksight.agent;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Wraps the actual delegate invocation and leaves the original target active when idle. */
public final class DispatchGate {
    private static final MethodHandle ACTIVE;
    private static final MethodHandle DISPATCH;
    private static final MethodHandle RUN;
    private static final MethodHandle RELAY;

    static {
        try {
            var lookup = MethodHandles.lookup();
            ACTIVE = lookup.findStatic(DispatchGate.class, "active", MethodType.methodType(boolean.class, long.class));
            DISPATCH = lookup.findStatic(DispatchGate.class, "dispatch", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, String.class, Object.class, Object.class));
            RUN = lookup.findStatic(DispatchGate.class, "run", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, Object.class));
            RELAY = lookup.findStatic(DispatchGate.class, "relay", MethodType.methodType(
                    Object.class, MethodHandle.class, long.class, RelaySite.class, Object.class, Object.class));
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private DispatchGate() {}

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type, long generation)
            throws NoSuchMethodException, IllegalAccessException {
        MethodHandle original = lookup.findVirtual(type.parameterType(0), name, type.dropParameterTypes(0, 1));
        MethodHandle test = MethodHandles.insertArguments(ACTIVE, 0, generation);
        MethodHandle recorded;
        if (name.equals("run")) {
            MethodHandle target = original.asType(MethodType.methodType(void.class, Object.class));
            recorded = MethodHandles.insertArguments(RUN, 0, target, generation);
        } else {
            MethodHandle target = original.asType(MethodType.methodType(void.class, Object.class, Object.class));
            recorded = MethodHandles.insertArguments(DISPATCH, 0, target, generation, name);
        }
        return new ConstantCallSite(MethodHandles.guardWithTest(test, recorded.asType(type), original));
    }

    record RelayTarget(Class<?> owner, String name, MethodType signature) {
        boolean matches(java.lang.reflect.Method method) {
            return method.getDeclaringClass().isInterface() && method.getDeclaringClass().isAssignableFrom(owner)
                    && method.getName().equals(name) && method.getReturnType() == signature.returnType()
                    && method.getParameterCount() == 1 && method.getParameterTypes()[0] == signature.parameterType(0);
        }
    }

    static final class RelaySite {
        final RelayTarget target;
        private final Class<?> registry;
        private final String provider;
        private Boolean registered;

        RelaySite(RelayTarget target, Class<?> registry, String provider) {
            this.target = target;
            this.registry = registry;
            this.provider = provider;
        }

        // Recording-owner thread only. A generic service factory also returns T, but
        // this registry must accept that same T for listener registration.
        boolean registered() {
            if (registered != null) return registered;
            registered = false;
            try {
                var result = registry.getMethod(provider).getGenericReturnType();
                if (!(result instanceof java.lang.reflect.TypeVariable<?>)) return false;
                for (String operation : new String[]{"register", "addListener", "subscribe"}) {
                    try {
                        var method = registry.getMethod(operation, Object.class);
                        if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())
                                && result.equals(method.getGenericParameterTypes()[0])) {
                            registered = true;
                            break;
                        }
                    } catch (NoSuchMethodException ignored) {}
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
            return registered;
        }
    }

    public static CallSite bootstrapRelay(MethodHandles.Lookup lookup, String name, MethodType type, long generation,
                                         Class<?> registry, String provider)
            throws NoSuchMethodException, IllegalAccessException {
        var target = new RelayTarget(type.parameterType(0), name, type.dropParameterTypes(0, 1));
        var original = lookup.findVirtual(target.owner(), name, target.signature());
        var erased = original.asType(MethodType.methodType(Object.class, Object.class, Object.class));
        var recorded = MethodHandles.insertArguments(RELAY, 0, erased, generation, new RelaySite(target, registry, provider));
        return new ConstantCallSite(MethodHandles.guardWithTest(MethodHandles.insertArguments(ACTIVE, 0, generation),
                recorded.asType(type), original));
    }

    private static Object relay(MethodHandle target, long generation, RelaySite site, Object delegate, Object argument)
            throws Throwable {
        long token = LocationRecorder.relay(generation, delegate, site);
        try {
            return (Object) target.invokeExact(delegate, argument);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }

    private static boolean active(long generation) { return CaptureGate.locationActive(generation); }

    private static void dispatch(MethodHandle target, long generation, String kind, Object delegate, Object event)
            throws Throwable {
        long token = LocationRecorder.dispatch(generation, delegate, event, kind);
        try {
            target.invokeExact(delegate, event);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }

    private static void run(MethodHandle target, long generation, Object delegate) throws Throwable {
        long token = LocationRecorder.dispatch(generation, delegate, null, "run");
        try {
            target.invokeExact(delegate);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }
}
