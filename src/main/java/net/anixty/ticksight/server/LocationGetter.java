package net.anixty.ticksight.server;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** A known, zero-argument accessor used only on the recorder's server thread. */
final class LocationGetter {
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final MethodType OBJECT_GETTER = MethodType.methodType(Object.class, Object.class);
    private static final LocationGetter MISSING = new LocationGetter(null);
    private MethodHandle handle;

    private LocationGetter(MethodHandle handle) {
        this.handle = handle == null ? null : handle.asType(OBJECT_GETTER);
    }

    static LocationGetter method(Class<?> owner, String name, Class<?> result) {
        try {
            return new LocationGetter(LOOKUP.findVirtual(owner, name, MethodType.methodType(result)));
        } catch (ReflectiveOperationException | SecurityException unavailable) {
            return MISSING;
        } catch (RuntimeException | Error failure) {
            if (unavailableMember(failure)) return MISSING;
            throw failure;
        }
    }

    static LocationGetter field(Class<?> owner, String name, String fieldType) {
        try {
            Class<?> type = Class.forName(fieldType, false, owner.getClassLoader());
            return new LocationGetter(MethodHandles.privateLookupIn(owner, LOOKUP).findGetter(owner, name, type));
        } catch (ReflectiveOperationException | SecurityException unavailable) {
            return MISSING;
        } catch (RuntimeException | Error failure) {
            if (unavailableMember(failure)) return MISSING;
            throw failure;
        }
    }

    Object read(Object owner) throws Throwable {
        if (handle == null) return null;
        try {
            return (Object) handle.invokeExact(owner);
        } catch (RuntimeException | Error failure) {
            if (!loaderRejection(failure)) throw failure;
            handle = null;
            return null;
        }
    }

    private static boolean unavailableMember(Throwable failure) {
        if (failure instanceof NoClassDefFoundError) {
            // A failing static initializer is a fault in the target, even on a later invocation.
            return failure.getCause() == null || failure.getCause() instanceof ClassNotFoundException;
        }
        return loaderRejection(failure);
    }

    private static boolean loaderRejection(Throwable failure) {
        if (failure.getClass() == RuntimeException.class) {
            String message = failure.getMessage();
            if (message == null || !message.startsWith("Attempted to load class ")
                    || !message.endsWith(" for invalid dist DEDICATED_SERVER")) return false;
            StackTraceElement[] frames = failure.getStackTrace();
            if (frames.length == 0) return false;
            String source = frames[0].getClassName();
            return source.equals("net.neoforged.fml.common.asm.RuntimeDistCleaner")
                    || source.equals("net.minecraftforge.fml.loading.RuntimeDistCleaner")
                    || source.equals("net.minecraftforge.fml.common.asm.RuntimeDistCleaner");
        }
        return failure.getClass().getName().equals("org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError");
    }
}
