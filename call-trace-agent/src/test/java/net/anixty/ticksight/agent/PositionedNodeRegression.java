package net.anixty.ticksight.agent;

import net.minecraft.core.BlockPos;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.invoke.*;
import java.lang.reflect.InvocationTargetException;
import java.util.*;

/** Drive the iterator rule on repeated loops and cross-check each side of the live registration. */
public final class PositionedNodeRegression {
    public static final class Node {}

    public static final class Key {
        private final Node member;
        private final BlockPos key;

        public Key(Node member, BlockPos key) {
            this.member = member;
            this.key = key;
        }

        public BlockPos position() {
            return key;
        }
    }

    public static class Network {
        private final Map<BlockPos, Node> nodes = new HashMap<>();

        public Node query(BlockPos p) {
            return nodes.get(p);
        }
    }

    public static final class Host {
        private final Set<Node> nodes = new LinkedHashSet<>();

        public boolean containsNode(Node n) {
            return nodes.contains(n);
        }
    }

    public static final class World {}

    public static class Runner {
        public List<Key> keys;
        public int mode;

        public int visit(World w) {
            int n = 0;
            for (Key k : keys) {
                if (k.position() == null) continue;
                n++;
                if (mode == 1) return n;
                if (mode == 2) throw new IllegalStateException();
            }
            for (Key k : keys) if (k.position() != null) n++;
            try {
                if (mode == 3) throw new IllegalStateException();
            } catch (IllegalStateException expected) {
                n++;
            }
            return n;
        }
    }

    private static long active, entries;

    public static long enter(
            long g, int kind, Object runner, Object world, Object tuple, String name) {
        if (active != 0
                || kind != LocationRecorder.POSITIONED_NODE
                || world == null
                || !(tuple instanceof Key)) throw new AssertionError("entry");
        return active = ++entries;
    }

    public static void exit(long g, long token, boolean failed) {
        if (token != 0 && token != active) throw new AssertionError("unbalanced");
        active = 0;
    }

    public static CallSite bootstrap(MethodHandles.Lookup caller, String name, MethodType type)
            throws Exception {
        return new ConstantCallSite(
                MethodHandles.lookup()
                        .findStatic(
                                PositionedNodeRegression.class,
                                name.equals("locationExit") ? "exit" : "enter",
                                type));
    }

    private static ClassNode read(Class<?> type) throws Exception {
        var c = new ClassNode();
        try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            new ClassReader(in).accept(c, ClassReader.EXPAND_FRAMES);
        }
        return c;
    }

    static void run() throws Exception {
        var net = new Network();
        var h = new Host();
        var a = new Node();
        var b = new Node();
        var pos = new BlockPos(-5, 3, 7);
        var key = new Key(a, pos);
        net.nodes.put(pos, a);
        h.nodes.add(a);
        PositionedNodes.inspect(Network.class, read(Network.class), 7);
        PositionedNodes.inspect(Host.class, read(Host.class), 7);
        if (PositionedNodes.match(net, key, BlockPos.class, 7) == null
                || !PositionedNodes.contains(h, a, 7)
                || PositionedNodes.match(net, key, BlockPos.class, 8) != null
                || PositionedNodes.contains(h, b, 7))
            throw new AssertionError("position membership");
        net.nodes.put(pos, b);
        if (PositionedNodes.match(net, key, BlockPos.class, 7) != null)
            throw new AssertionError("stale network entry");
        h.nodes.clear();
        if (PositionedNodes.contains(h, a, 7)) throw new AssertionError("stale physical node");
        var c = read(Runner.class);
        var m = c.methods.stream().filter(x -> x.name.equals("visit")).findFirst().orElseThrow();
        var desc = m.desc;
        m.desc = "(Lnet/minecraft/server/level/ServerLevel;)I";
        var gate =
                new Handle(
                        Opcodes.H_INVOKESTATIC,
                        Type.getInternalName(PositionedNodeRegression.class),
                        "bootstrap",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                        false);
        if (!RegistryPortLoop.wrapPositions(m, "visit", 7, gate))
            throw new AssertionError("loops not matched");
        m.desc = desc;
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        c.accept(cw);
        var bytes = cw.toByteArray();
        Class<?> runner =
                new ClassLoader(Runner.class.getClassLoader()) {
                    Class<?> define() {
                        return defineClass(Runner.class.getName(), bytes, 0, bytes.length);
                    }
                }.define();
        Object obj = runner.getConstructor().newInstance();
        runner.getField("keys").set(obj, List.of(key, new Key(b, null)));
        var invoke = runner.getMethod("visit", World.class);
        active = entries = 0;
        if (!invoke.invoke(obj, new World()).equals(2) || entries != 4 || active != 0)
            throw new AssertionError("multi-loop");
        runner.getField("mode").set(obj, 1);
        if (!invoke.invoke(obj, new World()).equals(1) || active != 0)
            throw new AssertionError("return");
        runner.getField("mode").set(obj, 2);
        try {
            invoke.invoke(obj, new World());
            throw new AssertionError("lost throw");
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalStateException) || active != 0) throw e;
        }
        runner.getField("mode").set(obj, 3);
        if (!invoke.invoke(obj, new World()).equals(3) || active != 0)
            throw new AssertionError("unrelated handler");
    }
}
