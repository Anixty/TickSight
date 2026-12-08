package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Current membership of a (position, node) loop item in both a network and a loaded block entity.
 */
public final class PositionedNodes {
    public record Match(Object position, Object node) {}

    private record Pair(Field position, Field node) {}

    private static final Pair INVALID = new Pair(null, null);

    private static boolean position(String desc) {
        return desc.equals("Lnet/minecraft/core/BlockPos;")
                || desc.equals("Lnet/minecraft/class_2338;");
    }

    static boolean positionGetter(String desc) {
        return desc.startsWith("()") && position(desc.substring(2));
    }

    private static boolean reader(String desc) {
        return desc.startsWith("(Lnet/minecraft/core/BlockPos;)L")
                || desc.startsWith("(Lnet/minecraft/class_2338;)L");
    }

    static boolean batch(int access, String desc) {
        return (access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT)) == 0
                && (desc.startsWith("(Lnet/minecraft/server/level/ServerLevel;)")
                        || desc.startsWith("(Lnet/minecraft/class_3218;)"));
    }

    static boolean possible(int access, String desc) {
        return reader(desc) || batch(access, desc);
    }

    // Resources nominate classes; only class bytes supplied by the transformer establish field
    // access.
    private static final ClassValue<Boolean> NETWORK =
            new ClassValue<>() {
                @Override
                protected Boolean computeValue(Class<?> type) {
                    if (!FaceSlotHosts.modClass(type)) return false;
                    Class<?> parent = type.getSuperclass();
                    if (parent != null && get(parent)) return true;
                    boolean[] found = new boolean[2];
                    FaceSlotHosts.header(
                            type,
                            new ClassVisitor(ASM9) {
                                @Override
                                public FieldVisitor visitField(
                                        int access,
                                        String name,
                                        String desc,
                                        String sig,
                                        Object val) {
                                    if ((access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC))
                                                    == (ACC_PRIVATE | ACC_FINAL)
                                            && desc.equals("Ljava/util/Map;")) found[0] = true;
                                    return null;
                                }

                                @Override
                                public MethodVisitor visitMethod(
                                        int access,
                                        String name,
                                        String desc,
                                        String sig,
                                        String[] ex) {
                                    if ((access & ACC_STATIC) == 0 && reader(desc)) found[1] = true;
                                    return null;
                                }
                            });
                    return found[0] && found[1];
                }
            };

    static boolean nominate(Class<?> type) {
        if (type == null || !NETWORK.get(type)) return false;
        TYPES.get(type).nominated = true;
        return true;
    }

    static boolean nominated(Class<?> type) {
        return type != null && TYPES.get(type).nominated;
    }

    private static final ClassValue<Pair> PAIRS =
            new ClassValue<>() {
                @Override
                protected Pair computeValue(Class<?> type) {
                    if (!FaceSlotHosts.modClass(type)
                            || type.getSuperclass() != Object.class && !type.isRecord())
                        return INVALID;
                    try {
                        Field pos = null, node = null;
                        for (Field f : type.getDeclaredFields()) {
                            if (Modifier.isStatic(f.getModifiers())) continue;
                            if (!Modifier.isPrivate(f.getModifiers())
                                    || !Modifier.isFinal(f.getModifiers())) return INVALID;
                            if (position(Type.getDescriptor(f.getType()))) {
                                if (pos != null) return INVALID;
                                pos = f;
                            } else {
                                if (node != null || !FaceSlotHosts.modClass(f.getType()))
                                    return INVALID;
                                node = f;
                            }
                        }
                        if (pos != null
                                && node != null
                                && pos.trySetAccessible()
                                && node.trySetAccessible()) return new Pair(pos, node);
                    } catch (RuntimeException | LinkageError unavailable) {
                        /* opaque tuple */
                    } catch (Error error) {
                        AgentSession.propagateUnlessClassLoadRejection(error);
                    }
                    return INVALID;
                }
            };

    private record Read(String descriptor, FaceSlotHosts.Slot field) {}

    private record Schema(long generation, List<Read> maps, List<Read> sets) {}

    private static final class State {
        volatile Schema schema;
        volatile boolean nominated;
    }

    private static final ClassValue<State> TYPES =
            new ClassValue<>() {
                @Override
                protected State computeValue(Class<?> type) {
                    return new State();
                }
            };

    static void inspect(Class<?> type, ClassNode c, long generation) {
        if (type == null) return;
        var maps = new ArrayList<Read>();
        var sets = new ArrayList<Read>();
        for (MethodNode m : c.methods) {
            if ((m.access & (ACC_STATIC | ACC_BRIDGE)) != 0
                    || !m.tryCatchBlocks.isEmpty()
                    || m.instructions.size() > 25) continue;
            var code = new ArrayList<AbstractInsnNode>();
            for (var n : m.instructions) if (n.getOpcode() >= 0) code.add(n);
            if (code.size() < 5
                    || code.size() > 6
                    || !load(code.get(0), 0)
                    || !load(code.get(2), 1)
                    || !(code.get(1) instanceof FieldInsnNode f)
                    || f.getOpcode() != GETFIELD
                    || !f.owner.equals(c.name)
                    || !(code.get(3) instanceof MethodInsnNode call)
                    || call.getOpcode() != INVOKEINTERFACE
                    || !f.desc.equals("L" + call.owner + ";")) continue;
            if (c.fields.stream()
                    .noneMatch(
                            fd ->
                                    fd.name.equals(f.name)
                                            && fd.desc.equals(f.desc)
                                            && (fd.access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC))
                                                    == (ACC_PRIVATE | ACC_FINAL))) continue;
            var slot = new FaceSlotHosts.Slot(type, f.name, f.desc);
            if (reader(m.desc)
                    && call.owner.equals("java/util/Map")
                    && call.name.equals("get")
                    && call.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")
                    && code.size() == 6
                    && code.get(4) instanceof TypeInsnNode cast
                    && cast.getOpcode() == CHECKCAST
                    && Type.getReturnType(m.desc).getInternalName().equals(cast.desc)
                    && code.get(5).getOpcode() == ARETURN)
                maps.add(new Read(Type.getReturnType(m.desc).getDescriptor(), slot));
            if (code.size() == 5
                    && code.get(4).getOpcode() == IRETURN
                    && m.desc.startsWith("(L")
                    && m.desc.endsWith(";)Z")
                    && Type.getArgumentTypes(m.desc).length == 1
                    && (call.owner.equals("java/util/SortedSet")
                            || call.owner.equals("java/util/Set"))
                    && call.name.equals("contains")
                    && call.desc.equals("(Ljava/lang/Object;)Z"))
                sets.add(new Read(Type.getArgumentTypes(m.desc)[0].getDescriptor(), slot));
        }
        TYPES.get(type).schema =
                new Schema(
                        generation,
                        maps.size() <= 4 ? List.copyOf(maps) : List.of(),
                        sets.size() <= 4 ? List.copyOf(sets) : List.of());
    }

    private static boolean load(AbstractInsnNode n, int local) {
        return n instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == local;
    }

    public static Match match(Object network, Object tuple, Class<?> positionType) {
        return match(network, tuple, positionType, LocationRecorder.activeGeneration());
    }

    static Match match(Object network, Object tuple, Class<?> positionType, long generation) {
        if (network == null || tuple == null || generation == 0) return null;
        Pair pair = PAIRS.get(tuple.getClass());
        if (pair == INVALID) return null;
        try {
            Object pos = pair.position.get(tuple), node = pair.node.get(tuple);
            if (pos == null
                    || pos.getClass() != positionType
                    || pair.position.getType() != positionType
                    || node == null) return null;
            String descriptor = Type.getDescriptor(pair.node.getType());
            for (Class<?> c = network.getClass();
                    FaceSlotHosts.modClass(c);
                    c = c.getSuperclass()) {
                Schema s = TYPES.get(c).schema;
                if (s == null || s.generation != generation) continue;
                for (Read r : s.maps)
                    if (r.descriptor.equals(descriptor)) {
                        Object value = r.field.get(network);
                        if (value instanceof Map<?, ?> m
                                && (m.getClass() == HashMap.class
                                        || m.getClass() == LinkedHashMap.class)
                                && m.get(pos) == node) return new Match(pos, node);
                    }
            }
        } catch (IllegalAccessException | RuntimeException | LinkageError unavailable) {
            return null;
        }
        return null;
    }

    public static boolean contains(Object host, Object node) {
        return contains(host, node, LocationRecorder.activeGeneration());
    }

    static boolean contains(Object host, Object node, long generation) {
        if (host == null || node == null || generation == 0) return false;
        for (Class<?> c = host.getClass(); FaceSlotHosts.modClass(c); c = c.getSuperclass()) {
            Schema s = TYPES.get(c).schema;
            if (s == null || s.generation != generation) continue;
            for (Read r : s.sets) {
                Object v = r.field.get(host);
                if (!(v instanceof Set<?> set)
                        || !(v.getClass() == TreeSet.class
                                || v.getClass() == HashSet.class
                                || v.getClass() == LinkedHashSet.class)
                        || set.size() > 64) continue;
                try {
                    for (Object n : set) if (n == node) return true;
                } catch (ConcurrentModificationException changed) {
                    return false;
                }
            }
        }
        return false;
    }

    private PositionedNodes() {}
}
