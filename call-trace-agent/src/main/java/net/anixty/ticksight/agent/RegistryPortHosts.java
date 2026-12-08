package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * Evidence for a directed record whose node is currently registered in a particular block entity.
 */
public final class RegistryPortHosts {
    public record Match(Object host, Object position, Object side, Object key) {}

    private record Schema(
            long generation,
            FaceSlotHosts.Slot position,
            FaceSlotHosts.Slot key,
            List<FaceSlotHosts.Slot> attachments,
            List<FaceSlotHosts.Slot> maps) {}

    private static final class State {
        volatile Schema schema;
    }

    private static final ClassValue<State> TYPES =
            new ClassValue<>() {
                @Override
                protected State computeValue(Class<?> type) {
                    return new State();
                }
            };
    private static final String HOLDER = "Lnet/minecraft/core/Holder;",
            OTHER_HOLDER = "Lnet/minecraft/class_6880;";

    private record Port(FaceSlotHosts.Slot node, FaceSlotHosts.Slot side) {}

    private static final Port NOT_A_PORT = new Port(null, null);
    // The JVM exposes the two record components directly. Do not retransform every record
    // containing a Direction merely to discover this stable layout.
    private static final ClassValue<Port> PORTS =
            new ClassValue<>() {
                @Override
                protected Port computeValue(Class<?> type) {
                    if (!type.isRecord()) return NOT_A_PORT;
                    try {
                        var parts = type.getRecordComponents();
                        if (parts.length != 2) return NOT_A_PORT;
                        FaceSlotHosts.Slot node = null, side = null;
                        for (var part : parts) {
                            var field = type.getDeclaredField(part.getName());
                            int flags = field.getModifiers();
                            if (!java.lang.reflect.Modifier.isPrivate(flags)
                                    || !java.lang.reflect.Modifier.isFinal(flags)
                                    || java.lang.reflect.Modifier.isStatic(flags)
                                    || field.getType() != part.getType()) return NOT_A_PORT;
                            String desc = Type.getDescriptor(part.getType());
                            var slot = new FaceSlotHosts.Slot(type, part.getName(), desc);
                            if (side(desc)) side = slot;
                            else if (part.getType().isInterface()) node = slot;
                        }
                        return node != null && side != null ? new Port(node, side) : NOT_A_PORT;
                    } catch (ReflectiveOperationException
                            | LinkageError
                            | RuntimeException unavailable) {
                        return NOT_A_PORT;
                    } catch (Error error) {
                        AgentSession.propagateUnlessClassLoadRejection(error);
                        return NOT_A_PORT;
                    }
                }
            };

    private RegistryPortHosts() {}

    static int fieldHint(String desc) {
        if (desc.equals(HOLDER) || desc.equals(OTHER_HOLDER)) return 1;
        if (desc.equals("Lnet/minecraft/core/BlockPos;")
                || desc.equals("Lnet/minecraft/class_2338;")) return 2;
        return 0;
    }

    static boolean side(String desc) {
        return desc.equals("Lnet/minecraft/core/Direction;")
                || desc.equals("Lnet/minecraft/class_2350;");
    }

    static boolean reader(String desc) {
        return desc.startsWith("(" + HOLDER + ")L") || desc.startsWith("(" + OTHER_HOLDER + ")L");
    }

    static boolean batch(String desc) {
        return desc.endsWith(")V")
                && (desc.startsWith("(Lnet/minecraft/server/level/ServerLevel;")
                        || desc.startsWith("(Lnet/minecraft/class_3218;"))
                && desc.contains("Ljava/util/List;");
    }

    static void inspect(Class<?> type, ClassNode c, long generation) {
        var fields = new HashMap<String, FaceSlotHosts.Slot>();
        var mapFields = new HashSet<String>();
        FaceSlotHosts.Slot position = null, key = null;
        int keys = 0, positions = 0;
        for (FieldNode f : c.fields) {
            if ((f.access & ACC_STATIC) != 0 || !f.desc.startsWith("L")) continue;
            var slot = new FaceSlotHosts.Slot(type, f.name, f.desc);
            fields.put(f.name, slot);
            if ((f.access & (ACC_PRIVATE | ACC_FINAL)) == (ACC_PRIVATE | ACC_FINAL)
                    && f.desc.equals("Ljava/util/Map;")) mapFields.add(f.name);
            if (fieldHint(f.desc) == 1) {
                key = slot;
                keys++;
            }
            if (fieldHint(f.desc) == 2) {
                positions++;
                if ((f.access & ACC_FINAL) != 0) position = slot;
            }
        }
        var set = new HashSet<FaceSlotHosts.Slot>();
        var clear = new HashSet<FaceSlotHosts.Slot>();
        var maps = new HashSet<FaceSlotHosts.Slot>();
        for (MethodNode m : c.methods) {
            if ((m.access & (ACC_STATIC | ACC_SYNTHETIC | ACC_BRIDGE)) != 0
                    || m.name.startsWith("<")) continue;
            if (keys == 1 && positions == 1 && position != null && m.desc.endsWith(")V")) {
                for (var n : m.instructions) {
                    if (!(n instanceof FieldInsnNode f)
                            || f.getOpcode() != PUTFIELD
                            || !c.name.equals(f.owner)) continue;
                    var slot = fields.get(f.name);
                    if (slot == null
                            || !slot.desc.equals(f.desc)
                            || slot == key
                            || slot == position) continue;
                    var arg = previous(n);
                    if (arg == null || !load(previous(arg), 0)) continue;
                    if (load(arg, 1) && m.desc.equals("(" + f.desc + ")V")) set.add(slot);
                    if (arg.getOpcode() == ACONST_NULL && m.desc.equals("()V")) clear.add(slot);
                }
            }
            if (reader(m.desc)) {
                // Only a named field actually returned through Map.get(holder) supplies a live
                // registry.
                // Never invoke the containing method, the key's equality/hashCode, or a foreign
                // map.
                FaceSlotHosts.Slot common = null;
                for (var n : m.instructions)
                    if (n.getOpcode() == ARETURN) {
                        var cast = previous(n);
                        var get = previous(cast);
                        var arg = previous(get);
                        var map = previous(arg);
                        if (!(cast instanceof TypeInsnNode t)
                                || cast.getOpcode() != CHECKCAST
                                || !Type.getReturnType(m.desc).getInternalName().equals(t.desc)
                                || !(get instanceof MethodInsnNode call)
                                || call.getOpcode() != INVOKEINTERFACE
                                || !call.owner.equals("java/util/Map")
                                || !call.name.equals("get")
                                || !call.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")
                                || !load(arg, 1)
                                || !(map instanceof FieldInsnNode f)
                                || f.getOpcode() != GETFIELD
                                || !c.name.equals(f.owner)
                                || !f.desc.equals("Ljava/util/Map;")
                                || !load(previous(map), 0)
                                || !mapFields.contains(f.name)
                                || common != null && common != fields.get(f.name)) {
                            common = null;
                            break;
                        }
                        common = fields.get(f.name);
                    }
                if (common != null) maps.add(common);
            }
        }
        set.retainAll(clear);
        TYPES.get(type).schema =
                new Schema(
                        generation,
                        positions == 1 ? position : null,
                        keys == 1 ? key : null,
                        set.size() <= 4 ? List.copyOf(set) : List.of(),
                        maps.size() <= 8 ? List.copyOf(maps) : List.of());
    }

    private static AbstractInsnNode previous(AbstractInsnNode n) {
        if (n == null) return null;
        for (n = n.getPrevious(); n != null && n.getOpcode() < 0; n = n.getPrevious()) {}
        return n;
    }

    private static boolean load(AbstractInsnNode n, int slot) {
        return n instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == slot;
    }

    public static Match match(Object port) {
        return match(port, LocationRecorder.activeGeneration());
    }

    static Match match(Object port, long generation) {
        if (port == null || generation == 0) return null;
        var p = PORTS.get(port.getClass());
        if (p == NOT_A_PORT) return null;
        Object side = p.side.get(port), node = p.node.get(port);
        if (side == null || node == null) return null;
        var ns = TYPES.get(node.getClass()).schema;
        if (ns == null || ns.generation != generation || ns.position == null || ns.key == null)
            return null;
        Object key = ns.key.get(node), position = ns.position.get(node), confirmed = null;
        if (key == null || position == null) return null;
        for (var attachment : ns.attachments) {
            Object host = attachment.get(node);
            if (host == null || !attachment.type.isInterface()) continue;
            var hs = TYPES.get(host.getClass()).schema;
            if (hs == null || hs.generation != generation) continue;
            for (var slot : hs.maps) {
                Object value = slot.get(host);
                if (!(value instanceof Map<?, ?> map)
                        || (value.getClass() != HashMap.class
                                && value.getClass() != IdentityHashMap.class
                                && value.getClass() != LinkedHashMap.class)
                        || map.size() > 64) continue;
                try {
                    for (var entry : map.entrySet())
                        if (entry.getValue() == node) {
                            if (entry.getKey() != key || confirmed != null) return null;
                            confirmed = host;
                        }
                } catch (ConcurrentModificationException changed) {
                    return null;
                }
                if (attachment.get(node) != host || ns.key.get(node) != key) return null;
            }
        }
        return confirmed == null ? null : new Match(confirmed, position, side, key);
    }
}
