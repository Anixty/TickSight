package net.anixty.ticksight.agent;

import java.lang.invoke.MethodHandles;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

public final class ServiceDispatchRegression {
    public interface Job { void execute(); }
    public interface Receiver { void refresh(Object world); }
    public static final class Catalog {
        private final Map<Class<?>, Receiver> handlers = new java.util.LinkedHashMap<>();
        public Receiver lookup(Class<?> key) { return handlers.get(key); }
        public void add(Receiver service) { handlers.put(Receiver.class, service); }
        public void notifyHandlers(Object world) { for (Receiver handler : handlers.values()) handler.refresh(world); }
        public void unrelated(Object world) { for (Receiver ignored : handlers.values()) handlers.get(Job.class).refresh(world); }
    }
    public record Bundle(Map<Class<?>, Object> types, Job[] jobs) {}
    public static final class Manager {
        private final Bundle bundle = prepare(this);
        public static Bundle prepare(Manager manager) {
            return new Bundle(new IdentityHashMap<>(), new Job[1]);
        }
        public Object find(Class<?> key) { return bundle.types().get(key); }
        public void step() { for (Job job : bundle.jobs()) job.execute(); }
        public void misleading() {
            for (Job job : bundle.jobs()) if (job != null) bundle.jobs()[0].execute();
        }
    }

    static void run() throws Exception {
        directMap();
        var klass = new ClassNode();
        try (var bytes = Manager.class.getResourceAsStream("/" + Type.getInternalName(Manager.class) + ".class")) {
            new ClassReader(bytes).accept(klass, ClassReader.EXPAND_FRAMES);
        }
        var tables = ServiceDispatch.registries(klass);
        if (tables.size() != 1) throw new AssertionError("no per-manager registry");
        for (var m : klass.methods) {
            if (ServiceDispatch.wrap(klass.name, tables, m, 1) != m.name.equals("step"))
                throw new AssertionError(m.name);
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        klass.accept(writer);
        // Preserve the actual receiver, side effects and exception when the site is idle.
        byte[] bytes = writer.toByteArray();
        var wrapped = new ClassLoader(Manager.class.getClassLoader()) {
            Class<?> define() { return defineClass(Manager.class.getName(), bytes, 0, bytes.length); }
        }.define();
        Object manager = wrapped.getConstructor().newInstance();
        var field = wrapped.getDeclaredField("bundle");
        if (!field.trySetAccessible()) throw new AssertionError("fixture cannot access own field");
        var bundle = (Bundle) field.get(manager);
        int[] calls = {0};
        bundle.jobs()[0] = () -> calls[0]++;
        wrapped.getMethod("step").invoke(manager);
        if (calls[0] != 1) throw new AssertionError("lost invocation");
        var failure = new IllegalArgumentException("sentinel");
        bundle.jobs()[0] = () -> { throw failure; };
        try {
            wrapped.getMethod("step").invoke(manager);
            throw new AssertionError("lost exception");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            if (expected.getCause() != failure) throw expected;
        }

        var lookup = MethodHandles.lookup();
        var registry = lookup.findGetter(Manager.class, "bundle", Bundle.class);
        var site = ServiceDispatch.Site.link(lookup, registry, Job[].class, "types", "jobs");
        if (site == null) throw new AssertionError("missing registry link");
        Manager first = new Manager(), second = new Manager();
        Job shared = () -> {};
        for (var owner : new Manager[]{first, second}) {
            owner.bundle.types().put(Job.class, shared);
            owner.bundle.jobs()[0] = shared;
        }
        try {
            if (!site.contains(first, shared, first.bundle.jobs(), 0)
                    || !site.contains(second, shared, second.bundle.jobs(), 0)
                    || site.contains(first, shared, second.bundle.jobs(), 0)
                    || site.contains(first, shared, first.bundle.jobs(), 1))
                throw new AssertionError("manager, array or element identity");
            first.bundle.types().put(Job.class, (Job) () -> {});
            if (site.contains(first, shared, first.bundle.jobs(), 0))
                throw new AssertionError("service not registered in manager");
        } catch (Throwable error) {
            throw new AssertionError(error);
        }
    }

    private static void directMap() throws Exception {
        var klass = new ClassNode();
        try (var bytes = Catalog.class.getResourceAsStream("/" + Type.getInternalName(Catalog.class) + ".class")) {
            new ClassReader(bytes).accept(klass, ClassReader.EXPAND_FRAMES);
        }
        var tables = ServiceDispatch.registries(klass);
        for (var m : klass.methods) {
            if (ServiceDispatch.wrap(klass.name, tables, m, 1) != m.name.equals("notifyHandlers"))
                throw new AssertionError("map registry: " + m.name);
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        klass.accept(writer);
        byte[] bytes = writer.toByteArray();
        var type = new ClassLoader(Catalog.class.getClassLoader()) {
            Class<?> define() { return defineClass(Catalog.class.getName(), bytes, 0, bytes.length); }
        }.define();
        var catalog = type.getConstructor().newInstance();
        var argument = new Object();
        Object[] seen = {null};
        type.getMethod("add", Receiver.class).invoke(catalog, (Receiver) value -> seen[0] = value);
        type.getMethod("notifyHandlers", Object.class).invoke(catalog, argument);
        if (seen[0] != argument) throw new AssertionError("lost forwarded argument");
    }

    /** Optional check of the actual manager class supplied on the command line. */
    public static void main(String[] args) throws Exception {
        run();
        if (args.length == 0) return;
        try (var jar = new JarFile(args[0]); var bytes = jar.getInputStream(jar.getJarEntry(args[1] + ".class"))) {
            var c = new ClassNode();
            new ClassReader(bytes).accept(c, ClassReader.EXPAND_FRAMES);
            var registries = ServiceDispatch.registries(c);
            var method = c.methods.stream().filter(m -> m.name.equals(args[2])).findFirst().orElseThrow();
            if (!ServiceDispatch.wrap(c.name, registries, method, 1)) throw new AssertionError("no service dispatch: " + args[2]);
            System.out.println(c.name + "#" + method.name + " matched " + registries);
        }
    }
}
