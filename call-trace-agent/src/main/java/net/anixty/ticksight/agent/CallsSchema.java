package net.anixty.ticksight.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;

/** Checks only published, initialized interfaces. No lookup may run the target's initializer. */
final class CallsSchema {
    enum Match { KEEP, EMPTY, UNKNOWN }

    // Exported by jdk.unsupported on JDK 17 and 21. Some newer runtimes removed
    // this query. Without it reflection alone cannot rule out a pending <clinit>.
    private static final MethodHandle NEEDS_INITIALIZATION = initializationQuery();

    private static MethodHandle initializationQuery() {
        try {
            var lookup = MethodHandles.lookup();
            Class<?> unsafe = Class.forName("sun.misc.Unsafe", false, null);
            var query = lookup.findVirtual(unsafe, "shouldBeInitialized", MethodType.methodType(boolean.class, Class.class));
            Object instance = lookup.findStatic(unsafe, "getUnsafe", MethodType.methodType(unsafe)).invoke();
            return query.bindTo(instance);
        } catch (Exception | LinkageError unavailable) {
            return null;
        } catch (Error fatal) {
            throw fatal;
        } catch (Throwable unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    static boolean available() { return NEEDS_INITIALIZATION != null; }

    static Match match(Class<?> type) {
        // A constructor in an ordinary class is part of an exact call tree.
        if (!type.isInterface()) return Match.KEEP;
        if (NEEDS_INITIALIZATION == null) return Match.UNKNOWN;
        try {
            if ((boolean) NEEDS_INITIALIZATION.invokeExact(type)) return Match.UNKNOWN;
            for (var method : type.getDeclaredMethods()) {
                int flags = method.getModifiers();
                if (!Modifier.isAbstract(flags) && !Modifier.isNative(flags)) return Match.KEEP;
            }
            // An initialized interface has no future <clinit> invocation and no constructor.
            return Match.EMPTY;
        } catch (Exception | LinkageError unavailable) {
            return Match.UNKNOWN;
        } catch (Error failed) {
            AgentSession.propagateUnlessClassLoadRejection(failed);
            return Match.UNKNOWN;
        } catch (Throwable unexpected) {
            throw new AssertionError(unexpected);
        }
    }
}
