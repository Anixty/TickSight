package fixture.relay;

import fixture.relay.event.tick.Pulse;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;

/** An independent event publisher with erased invoker access and two different forwarding layouts. */
public final class RelayFixture {
    public interface Channel<T> { T current(); void addListener(T listener); }
    private static final class Slot<T> implements Channel<T> {
        private T listener;
        public T current() { return listener; }
        public void addListener(T value) { listener = value; }
    }
    public interface Service<T> { T current(); }
    public interface Listener { Object notify(Object input) throws Throwable; }

    private static final Channel<Listener> CHANNEL = new Slot<>();
    private static final Channel<Listener> INNER = new Slot<>();
    private static final Service<Listener> SERVICE = CHANNEL::current;
    public static final Object VALUE = new Object();
    public static int audits;
    public static final RuntimeException ERROR = new IllegalArgumentException("listener failure");
    public static final class Located implements Listener {
        public Object notify(Object input) { return VALUE; }
    }
    public static final class UnwrappedOnly implements Listener {
        public Object notify(Object input) { return VALUE; }
    }
    public static final class ServiceOnly implements Listener {
        public Object notify(Object input) { return VALUE; }
    }
    public static final class UnrelatedOnly implements Listener {
        public Object notify(Object input) { return VALUE; }
    }
    public static final class Nested implements Listener {
        public Object notify(Object input) throws Throwable { return nested((Pulse)input); }
    }
    public static final class Failing implements Listener {
        public Object notify(Object input) { throw ERROR; }
    }
    public static Object fire(Pulse input) throws Throwable { return CHANNEL.current().notify(input); }
    private static Object nested(Pulse input) throws Throwable { return INNER.current().notify(input); }
    public static Object service(Pulse input) throws Throwable { return SERVICE.current().notify(input); }
    public static void select(Listener listener, Listener child) { CHANNEL.addListener(listener); INNER.addListener(child); }
    public static Listener fanout(boolean handles, Listener... listeners) {
        var registered = List.of(listeners);
        return (Listener) Proxy.newProxyInstance(Listener.class.getClassLoader(), new Class<?>[]{Listener.class},
                (proxy, method, arguments) -> {
                    Object result = null;
                    for (Listener listener : registered) {
                        result = handles ? byHandle(listener, method, arguments) : byMethod(arguments, method, listener);
                    }
                    return result;
                });
    }
    public static Listener guarded(boolean audit, Listener... listeners) {
        return (Listener) Proxy.newProxyInstance(Listener.class.getClassLoader(), new Class<?>[]{Listener.class},
                (proxy, method, arguments) -> {
                    Object result = null;
                    for (var listener : listeners) result = audit ? audited(listener, method, arguments)
                            : unwrapped(listener, method, arguments);
                    return result;
                });
    }
    private static Object unwrapped(Object receiver, Method method, Object[] args) throws Throwable {
        try { return method.invoke(receiver, args); }
        catch (InvocationTargetException error) { throw error.getCause(); }
    }
    private static Object audited(Object receiver, Method method, Object[] args) throws Throwable {
        try { return method.invoke(receiver, args); }
        catch (InvocationTargetException error) { audits++; throw error.getCause(); }
    }
    // The method handle is bound and invoked immediately in the stock registry.
    private static Object byHandle(Object listener, Method method, Object[] arguments) throws Throwable {
        return MethodHandles.lookup().unreflect(method).bindTo(listener).invokeWithArguments(arguments);
    }
    private static Object byMethod(Object[] arguments, Method method, Object listener) throws Throwable {
        return method.invoke(listener, arguments);
    }
    public static Object unrelated(Listener listener, Pulse pulse) throws Throwable {
        return byHandle(listener, Listener.class.getMethod("notify", Object.class), new Object[]{pulse});
    }
}
