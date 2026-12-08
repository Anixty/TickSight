package net.anixty.ticksight.agent;

import net.minecraft.core.*;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.invoke.*;
import java.util.*;

/**
 * Exercise independent registration/attachment checks and real verifier frames on the measured
 * loop.
 */
public final class RegistryPortRegression {
    interface Attachment {}
    public interface Member {}

    public static final class Node implements Member {
        final BlockPos position = new BlockPos(-17, 5, 4);
        final Holder<?> key;
        Attachment owner;

        Node(Holder<?> key) {
            this.key = key;
        }

        void attach(Attachment value) {
            owner = value;
        }

        void detach() {
            owner = null;
        }
    }

    public record Port(Member node, Direction side) {}

    static final class Hub implements Attachment {
        private final Map<Holder<?>, Node> nodes = new HashMap<>();

        Node registered(Holder<?> key) {
            return nodes.get(key);
        }
    }

    public static final class Runner {
        public static int visit(List<Port> ports, int fail) {
            long visited = 0;
            for (Port port : ports) {
                if (port.side() == Direction.DOWN) continue;
                if (port.side() == Direction.UP) break;
                if (fail == 2) return 12;
                checkOpen();
                if (fail == 1) throw new IllegalStateException("test");
                visited++;
            }
            checkClosed();
            return (int) visited;
        }
    }

    private static long active, entries;

    public static void checkOpen() {
        if (active == 0) throw new AssertionError("iteration not recorded");
    }

    public static void checkClosed() {
        if (active != 0) throw new AssertionError("escaped loop");
    }

    public static long enter(long gen, int kind, Object receiver, Object a, Object b, String op) {
        if (active != 0 || kind != LocationRecorder.REGISTRY_PORT || !(receiver instanceof Port))
            throw new AssertionError("bad iteration entry");
        return active = ++entries;
    }

    public static void exit(long gen, long token, boolean failed) {
        if (token != 0 && token != active) throw new AssertionError("unbalanced port");
        active = 0;
    }

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type)
            throws Exception {
        return new ConstantCallSite(
                MethodHandles.lookup()
                        .findStatic(
                                RegistryPortRegression.class,
                                name.equals("locationExit") ? "exit" : "enter",
                                type));
    }

    private static ClassNode read(Class<?> type) throws Exception {
        var klass = new ClassNode();
        try (var stream = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            new ClassReader(stream).accept(klass, ClassReader.EXPAND_FRAMES);
        }
        return klass;
    }

    static void run() throws Exception {
        for (var type : new Class<?>[] {Port.class, Node.class, Hub.class})
            RegistryPortHosts.inspect(type, read(type), 1);
        var key = new Holder<>() {};
        var node = new Node(key);
        var hub = new Hub();
        var port = new Port(node, Direction.EAST);
        hub.nodes.put(key, node);
        node.attach(hub);
        var found = RegistryPortHosts.match(port, 1);
        if (found == null
                || found.host() != hub
                || found.side() != Direction.EAST
                || found.key() != key
                || found.position() != node.position)
            throw new AssertionError("missing registration");
        if (RegistryPortHosts.match(port, 2) != null)
            throw new AssertionError("stale registration schema");
        node.detach();
        if (RegistryPortHosts.match(port, 1) != null) throw new AssertionError("detached");
        node.attach(hub);
        var other = new Holder<>() {};
        hub.nodes.put(other, node);
        if (RegistryPortHosts.match(port, 1) != null)
            throw new AssertionError("ambiguous registration");
        hub.nodes.remove(key);
        if (RegistryPortHosts.match(port, 1) != null) throw new AssertionError("different key");
        var runner = read(Runner.class);
        var method =
                runner.methods.stream()
                        .filter(m -> m.name.equals("visit"))
                        .findFirst()
                        .orElseThrow();
        var gate =
                new Handle(
                        Opcodes.H_INVOKESTATIC,
                        Type.getInternalName(RegistryPortRegression.class),
                        "bootstrap",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                        false);
        if (!RegistryPortLoop.wrap(method, "visit", 1, gate))
            throw new AssertionError("loop not matched");
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        runner.accept(cw);
        var bytes = cw.toByteArray();
        Class<?> instrumented =
                new ClassLoader(RegistryPortRegression.class.getClassLoader()) {
                    Class<?> load() {
                        return defineClass(Runner.class.getName(), bytes, 0, bytes.length);
                    }
                }.load();
        var visit = instrumented.getMethod("visit", List.class, int.class);
        var list =
                List.of(new Port(node, Direction.DOWN), port, new Port(node, Direction.UP), port);
        entries = active = 0;
        if (!visit.invoke(null, list, 0).equals(1) || entries != 3 || active != 0)
            throw new AssertionError("wrong loop scopes");
        if (!visit.invoke(null, list, 2).equals(12) || active != 0)
            throw new AssertionError("early return");
        try {
            visit.invoke(null, list, 1);
            throw new AssertionError("throw lost");
        } catch (java.lang.reflect.InvocationTargetException exc) {
            if (!(exc.getCause() instanceof IllegalStateException)) throw exc;
        }
        checkClosed();
    }
}
