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
    private static final MethodHandle TICKER;
    private static final MethodHandle ENTITY_DISPATCH;
    private static final MethodHandle SERVICE_DISPATCH;

    static {
        try {
            var lookup = MethodHandles.lookup();
            ACTIVE = lookup.findStatic(DispatchGate.class, "active", MethodType.methodType(boolean.class, long.class));
            DISPATCH = lookup.findStatic(DispatchGate.class, "dispatch", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, boolean.class, String.class, Object.class, Object.class));
            RUN = lookup.findStatic(DispatchGate.class, "run", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, boolean.class, Object.class));
            RELAY = lookup.findStatic(DispatchGate.class, "relay", MethodType.methodType(
                    Object.class, MethodHandle.class, long.class, RelaySite.class, Object.class, Object.class));
            TICKER = lookup.findStatic(DispatchGate.class, "tick", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, Object.class, Object.class, Object.class, Object.class, Object.class));
            ENTITY_DISPATCH = lookup.findStatic(DispatchGate.class, "dispatchEntity", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, String.class, Object.class, Object.class));
            SERVICE_DISPATCH = lookup.findStatic(DispatchGate.class, "dispatchService", MethodType.methodType(
                    void.class, MethodHandle.class, long.class, ServiceDispatch.Site.class, String.class,
                    Object.class, Object.class, Object.class, Object[].class, int.class));
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private DispatchGate() {}

    public static CallSite bootstrapService(MethodHandles.Lookup lookup, String name, MethodType type, long generation,
                                            MethodHandle original, MethodHandle registry, String map, String array) {
        int originalArity = original.type().parameterCount();
        var idle = MethodHandles.dropArguments(original, originalArity, type.parameterList().subList(originalArity, type.parameterCount()));
        var site = ServiceDispatch.Site.link(lookup, registry, type.parameterType(originalArity + 1), map, array);
        if (site == null) return new ConstantCallSite(idle);
        var target = originalArity == 1 ? MethodHandles.dropArguments(original, 1, Object.class) : original;
        target = target.asType(MethodType.methodType(void.class, Object.class, Object.class));
        String operation = originalArity == 1 ? name : name + original.type().dropParameterTypes(0, 1).toMethodDescriptorString();
        var active = MethodHandles.insertArguments(SERVICE_DISPATCH, 0, target, generation, site, operation);
        if (originalArity == 1) active = MethodHandles.insertArguments(active, 1, (Object)null);
        return new ConstantCallSite(MethodHandles.guardWithTest(MethodHandles.insertArguments(ACTIVE, 0, generation),
                active.asType(type), idle));
    }

    private static void dispatchService(MethodHandle target, long generation, ServiceDispatch.Site site, String name,
                                        Object service, Object argument, Object manager, Object[] members, int i) throws Throwable {
        long token = 0;
        try {
            if (site.contains(manager, service, members, i))
                token = LocationRecorder.serviceDispatch(generation, manager, service, name);
        } catch (RuntimeException | LinkageError unavailable) {
            // Optional metadata. Preserve the original invocation on this execution path.
        }
        boolean failed = true;
        try {
            target.invokeExact(service, argument);
            failed = false;
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, failed);
        }
    }

    public static CallSite bootstrapSidedRead(MethodHandles.Lookup lookup,String name,MethodType type,long generation,
                                              MethodHandle original) {
        return SidedStateDispatch.bootstrapRead(name,type,original,MethodHandles.insertArguments(ACTIVE,0,generation));
    }

    public static CallSite bootstrapSidedCall(MethodHandles.Lookup lookup,String name,MethodType type,long generation,
                                              MethodHandle getter,MethodHandle callback,String operation) {
        return SidedStateDispatch.bootstrapCall(name,type,generation,getter,callback,operation,MethodHandles.insertArguments(ACTIVE,0,generation));
    }
    public static CallSite bootstrapStateReceipt(MethodHandles.Lookup lookup,String name,MethodType type,long generation,MethodHandle get){
        return SidedStateDispatch.bootstrapReceipt(name,type,generation,get,MethodHandles.insertArguments(ACTIVE,0,generation));
    }
    public static CallSite bootstrapStateValue(MethodHandles.Lookup lookup,String name,MethodType type){
        return SidedStateDispatch.bootstrapValue(type);
    }
    public static CallSite bootstrapStateUse(MethodHandles.Lookup lookup,String name,MethodType type,long generation,MethodHandle target,String op){
        return SidedStateDispatch.bootstrapUse(type,generation,target,op,MethodHandles.insertArguments(ACTIVE,0,generation));
    }

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type, long generation)
            throws NoSuchMethodException, IllegalAccessException {
        return invocation(lookup, name, type, generation, false);
    }

    public static CallSite bootstrapCallback(MethodHandles.Lookup lookup, String name, MethodType type, long generation)
            throws NoSuchMethodException, IllegalAccessException {
        return invocation(lookup, name, type, generation, true);
    }

    public static CallSite bootstrapTicker(MethodHandles.Lookup lookup, String name, MethodType type, long generation)
            throws NoSuchMethodException, IllegalAccessException {
        var original = lookup.findVirtual(type.parameterType(0), name, type.dropParameterTypes(0, 1));
        var erased = original.asType(MethodType.genericMethodType(5).changeReturnType(void.class));
        var recorded = MethodHandles.insertArguments(TICKER, 0, erased, generation);
        return new ConstantCallSite(MethodHandles.guardWithTest(MethodHandles.insertArguments(ACTIVE, 0, generation),
                recorded.asType(type), original));
    }

    public static CallSite bootstrapEntityDispatch(MethodHandles.Lookup lookup, String name, MethodType type, long generation,
                                                  MethodHandle original, String operation) {
        var idle = MethodHandles.dropArguments(original, 1, type.parameterType(1));
        // The JVM has already linked this signature. A concrete non-entity parameter can never
        // admit an entity: retain the original even during capture, without loading game types.
        Class<?> parameter = type.parameterType(0);
        if (!parameter.isInterface() && parameter != Object.class) {
            Class<?> parent = parameter;
            while (parent != null && !LocationSymbols.type(parent.getName().replace('.', '/')).equals("net/minecraft/world/entity/Entity"))
                parent = parent.getSuperclass();
            if (parent == null) return new ConstantCallSite(idle);
        }
        var target = original.asType(MethodType.methodType(void.class, Object.class));
        var active = MethodHandles.insertArguments(ENTITY_DISPATCH, 0, target, generation, operation);
        return new ConstantCallSite(MethodHandles.guardWithTest(MethodHandles.insertArguments(ACTIVE, 0, generation),
                active.asType(type), idle));
    }

    private static void dispatchEntity(MethodHandle target, long generation, String operation, Object entity, Object level) throws Throwable {
        long token = LocationRecorder.enterOperation(generation, LocationRecorder.DISPATCHED_ENTITY, entity, level, null, operation);
        try {
            target.invokeExact(entity);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }

    private static void tick(MethodHandle target, long generation, Object ticker, Object level, Object position,
                             Object state, Object blockEntity) throws Throwable {
        long token = LocationRecorder.enterOperation(generation, LocationRecorder.TICKER_TARGET, blockEntity, level, position,
                "BlockEntityTicker.tick");
        try {
            target.invokeExact(ticker, level, position, state, blockEntity);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }

    private static CallSite invocation(MethodHandles.Lookup lookup, String name, MethodType type, long generation,
                                       boolean callback) throws NoSuchMethodException, IllegalAccessException {
        MethodHandle original = lookup.findVirtual(type.parameterType(0), name, type.dropParameterTypes(0, 1));
        MethodHandle test = MethodHandles.insertArguments(ACTIVE, 0, generation);
        MethodHandle recorded;
        if (name.equals("run")) {
            MethodHandle target = original.asType(MethodType.methodType(void.class, Object.class));
            recorded = MethodHandles.insertArguments(RUN, 0, target, generation, callback);
        } else {
            MethodHandle target = original.asType(MethodType.methodType(void.class, Object.class, Object.class));
            recorded = MethodHandles.insertArguments(DISPATCH, 0, target, generation, callback, name);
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

    private static void dispatch(MethodHandle target, long generation, boolean callback, String kind, Object delegate, Object event)
            throws Throwable {
        long token = callback ? LocationRecorder.callback(generation, delegate, kind)
                : LocationRecorder.dispatch(generation, delegate, event, kind);
        try {
            target.invokeExact(delegate, event);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }

    private static void run(MethodHandle target, long generation, boolean callback, Object delegate) throws Throwable {
        long token = callback ? LocationRecorder.callback(generation, delegate, "run")
                : LocationRecorder.dispatch(generation, delegate, null, "run");
        try {
            target.invokeExact(delegate);
        } finally {
            if (token != 0) LocationRecorder.exit(generation, token, false);
        }
    }
}
