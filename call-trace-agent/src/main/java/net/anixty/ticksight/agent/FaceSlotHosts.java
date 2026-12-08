package net.anixty.ticksight.agent;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Confirms a live reciprocal face slot without executing an accessor supplied by a mod. */
public final class FaceSlotHosts {
    public record Match(Object host, Object side, Object associatedItem) {
        Match(Object host, Object side) { this(host, side, null); }
    }
    private static final String DIRECTION = "net/minecraft/core/Direction";
    private record Fields(Slot host, Slot side) {}
    private static final Fields NONE = new Fields(null, null);
    private static final Fields AMBIGUOUS = new Fields(null, null);
    private static final class State {
        volatile int hint = -1;
        volatile boolean directionReader;
        volatile boolean portSupport;
        volatile int sidedDispatchHint = -1;
        volatile Set<String> callbacks;
        volatile Fields declared = NONE;
        volatile Fields combined;
        volatile Map<String, Step> readers = Map.of();
        volatile long generation;
    }
    private static final ClassValue<State> TYPES = new ClassValue<>() {
        @Override protected State computeValue(Class<?> type) { return new State(); }
    };
    private record Step(Slot field, String next) {}

    /** Resolve exactly this descriptor. Enumerating all members can load client classes on a dedicated server. */
    static final class Slot {
        final Class<?> owner;
        final String name, desc;
        Class<?> type;
        MethodHandle getter;
        boolean tried;
        Slot(Class<?> owner, String name, String desc) { this.owner = owner; this.name = name; this.desc = desc; }
        Object get(Object instance) {
            if (!tried) {
                tried = true;
                try {
                    type = MethodType.fromMethodDescriptorString("()" + desc, owner.getClassLoader()).returnType();
                    getter = MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findGetter(owner, name, type)
                            .asType(MethodType.methodType(Object.class, Object.class));
                } catch (IllegalAccessException | NoSuchFieldException | RuntimeException | LinkageError unavailable) { return null; }
            }
            if (getter == null) return null;
            try { return (Object) getter.invokeExact(instance); }
            catch (RuntimeException | LinkageError unavailable) { return null; }
            catch (Error error) { throw error; }
            catch (Throwable impossible) { throw new AssertionError(impossible); }
        }
    }

    private FaceSlotHosts() {}
    static boolean modClass(Class<?> c) {
        return c != null && c.getClassLoader() != null && c.getClassLoader() != ClassLoader.getPlatformClassLoader()
                && !c.getName().startsWith("net.minecraft.") && !c.getName().startsWith("net.neoforged.")
                && !c.getName().startsWith("net.minecraftforge.") && !c.getName().startsWith("net.fabricmc.")
                && !c.isInterface() && !c.isArray() && !c.isEnum();
    }
    private static boolean direction(String type) { return DIRECTION.equals(LocationSymbols.type(type)); }
    static boolean reader(int access, String desc) {
        if ((access & (ACC_STATIC | ACC_ABSTRACT | ACC_NATIVE | ACC_BRIDGE)) != 0) return false;
        return desc.startsWith("(Lnet/minecraft/core/Direction;)L") || desc.startsWith("(Lnet/minecraft/class_2350;)L");
    }
    private static int fieldKind(String desc) {
        return switch (desc) {
            case "Lnet/minecraft/world/level/block/entity/BlockEntity;", "Lnet/minecraft/class_2586;" -> 1;
            case "Lnet/minecraft/core/Direction;", "Lnet/minecraft/class_2350;" -> 2;
            default -> 0;
        };
    }

    // Original classfile declarations are a selection hint. Only live JVM input below can grant attribution.
    static boolean header(Class<?> type, ClassVisitor visitor) {
        return header(type, Type.getInternalName(type), visitor);
    }

    static boolean header(Class<?> type, String internalName, ClassVisitor visitor) {
        String resource = "/" + internalName + ".class";
        try (var in = type.getResourceAsStream(resource)) {
            if (in == null) return false;
            if (internalName.equals(Type.getInternalName(type)))
                visitor = SubscriberRegistry.observeHeader(type, visitor);
            new ClassReader(in).accept(visitor, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            return true;
        } catch (IOException | RuntimeException | LinkageError unavailable) { return false; }
    }

    private static int hint(Class<?> c) {
        if (!modClass(c)) return 0;
        State s = TYPES.get(c);
        if (s.hint >= 0) return s.hint;
        int parent = hint(c.getSuperclass());
        if (parent == 3) return s.hint = 3;
        if (parent == 0 && c.getInterfaces().length == 0 && c.getSuperclass() == Object.class) return s.hint = 0;
        int[] bits = {parent, 0};
        int[] dispatchFields = {0};
        boolean[] dispatchMethods = new boolean[2];
        boolean readHeader = header(c, new ClassVisitor(ASM9) {
            @Override public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                if ((access & ACC_STATIC) == 0) {
                    if ((access & ACC_FINAL) != 0 && desc.startsWith("L")) dispatchFields[0]++;
                    bits[0] |= fieldKind(desc);
                    bits[1] |= RegistryPortHosts.fieldHint(desc);
                }
                return null;
            }
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] ex) {
                if ((access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE)) == 0 && !name.startsWith("<")) {
                    dispatchMethods[0] |= desc.startsWith("()L");
                    dispatchMethods[1] |= desc.endsWith(")V");
                }
                if (reader(access, desc)) s.directionReader = true;
                if (RegistryPortHosts.reader(desc) || RegistryPortHosts.batch(desc)) s.portSupport = true;
                return null;
            }
        });
        if (readHeader) s.sidedDispatchHint = dispatchFields[0] >= 2 && dispatchMethods[0] && dispatchMethods[1] ? 1 : 0;
        s.portSupport |= bits[1] == 3;
        return s.hint = bits[0];
    }
    static boolean candidate(Class<?> type) { return hint(type) == 3; }
    static boolean selectedReader(Class<?> type) { return TYPES.get(type).directionReader; }
    static boolean possibleSidedDispatch(Class<?> type) { return TYPES.get(type).sidedDispatchHint != 0; }
    static boolean portSupport(Class<?> type) { return TYPES.get(type).portSupport; }
    static Set<String> callbacks(Class<?> type) {
        if (!candidate(type)) return Set.of();
        State s = TYPES.get(type);
        if (s.callbacks == null) {
            var methods = new HashSet<String>();
            var seen = new HashSet<Class<?>>();
            for (Class<?> c = type; modClass(c); c = c.getSuperclass())
                for (Class<?> contract : c.getInterfaces()) contractMethods(contract, seen, methods);
            s.callbacks = Set.copyOf(methods);
        }
        return s.callbacks;
    }
    private static void contractMethods(Class<?> contract, Set<Class<?>> seen, Set<String> methods) {
        if (contract.getClassLoader() == null || !seen.add(contract) || seen.size() > 128) return;
        header(contract, new ClassVisitor(ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ((access & (ACC_STATIC | ACC_PRIVATE | ACC_BRIDGE)) == 0 && (!desc.startsWith("()") || desc.equals("()V")))
                    methods.add(name + desc);
                return null;
            }
        });
        for (Class<?> parent : contract.getInterfaces()) contractMethods(parent, seen, methods);
    }

    static Set<String> preparedCallbacks(Class<?> type) {
        Set<String> known = TYPES.get(type).callbacks;
        return known == null ? Set.of() : known;
    }

    private static Fields fields(Class<?> type, long generation) {
        if (type == Object.class) return NONE;
        if (!modClass(type)) return AMBIGUOUS;
        State state = TYPES.get(type);
        if (state.generation != generation) return AMBIGUOUS;
        if (state.combined != null) return state.combined;
        Fields local = state.declared, parent = fields(type.getSuperclass(), generation);
        if (local == AMBIGUOUS || parent == AMBIGUOUS || local.host != null && parent.host != null
                || local.side != null && parent.side != null) return AMBIGUOUS;
        return state.combined = new Fields(local.host != null ? local.host : parent.host, local.side != null ? local.side : parent.side);
    }

    // Only the bytes supplied by the JVM transformer can grant a reader. A resource from the original jar
    // can differ from the actual implementation after loader transformers and mixins have run.
    static boolean inspect(Class<?> type, ClassNode klass, long generation) {
        Slot host = null, side = null;
        boolean multiple = false;
        for (FieldNode f : klass.fields) {
            if ((f.access & ACC_STATIC) != 0) continue;
            switch (fieldKind(f.desc)) {
                case 1 -> { multiple |= host != null; host = new Slot(type, f.name, f.desc); }
                case 2 -> { multiple |= side != null; side = new Slot(type, f.name, f.desc); }
            }
        }
        var steps = new HashMap<String, Step>();
        for (MethodNode m : klass.methods) {
            if (!reader(m.access, m.desc) || !m.tryCatchBlocks.isEmpty()) continue;
            Step step = parse(type, m);
            if (step != null) steps.put(m.name + m.desc, step);
        }
        State s = TYPES.get(type);
        if (!preparedCallbacks(type).isEmpty()) FaceSlotItems.inspect(type, klass, generation);
        s.declared = multiple ? AMBIGUOUS : new Fields(host, side);
        s.combined = null;
        s.readers = steps.size() <= 16 ? Map.copyOf(steps) : Map.of();
        s.generation = generation;
        return !s.readers.isEmpty();
    }

    private static Step parse(Class<?> type, MethodNode method) {
        List<AbstractInsnNode> code = new ArrayList<>();
        for (var n : method.instructions) if (n.getOpcode() >= 0) code.add(n);
        // The middle/centre slot has no Direction. Only follow the non-null branch, never read it.
        if (code.size() >= 3 && var(code.get(0), ALOAD, 1) && code.get(1) instanceof JumpInsnNode j && j.getOpcode() == IFNONNULL) {
            int target = code.indexOf(next(j.label));
            if (target < 2) return null;
            code = code.subList(target, code.size());
        }
        if (code.size() == 5 && var(code.get(0), ALOAD, 0) && code.get(1) instanceof FieldInsnNode f
                && var(code.get(2), ALOAD, 1) && code.get(3) instanceof MethodInsnNode call && call.getOpcode() == INVOKEVIRTUAL
                && call.desc.equals(method.desc) && f.desc.equals("L" + call.owner + ";") && code.get(4).getOpcode() == ARETURN) {
            Slot field = field(type, f);
            return field == null ? null : new Step(field, call.name + call.desc);
        }
        FieldInsnNode guard = null;
        if (code.size() >= 6 && var(code.get(0), ALOAD, 0) && code.get(1) instanceof FieldInsnNode f
                && code.get(2) instanceof JumpInsnNode j && j.getOpcode() == IFNONNULL && next(j.label) == code.get(5)
                && code.get(3).getOpcode() == ACONST_NULL && code.get(4).getOpcode() == ARETURN) {
            guard = f;
            code = code.subList(5, code.size());
        }
        FieldInsnNode array;
        if (code.size() == 6 && var(code.get(0), ALOAD, 0) && code.get(1) instanceof FieldInsnNode f
                && var(code.get(2), ALOAD, 1) && ordinal(code.get(3))) array = f;
        else if (code.size() == 8 && var(code.get(0), ALOAD, 1) && ordinal(code.get(1))
                && code.get(2) instanceof VarInsnNode store && store.getOpcode() == ISTORE
                && var(code.get(3), ALOAD, 0) && code.get(4) instanceof FieldInsnNode f
                && var(code.get(5), ILOAD, store.var)) array = f;
        else return null;
        if (code.get(code.size() - 2).getOpcode() != AALOAD || code.get(code.size() - 1).getOpcode() != ARETURN
                || !array.desc.equals("[" + Type.getReturnType(method.desc).getDescriptor())
                || guard != null && (guard.getOpcode() != GETFIELD || !guard.owner.equals(array.owner)
                        || !guard.name.equals(array.name) || !guard.desc.equals(array.desc))) return null;
        var field = field(type, array);
        return field == null ? null : new Step(field, null);
    }
    private static AbstractInsnNode next(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }
    private static boolean var(AbstractInsnNode n, int opcode, int slot) {
        return n instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == slot;
    }
    private static boolean ordinal(AbstractInsnNode n) {
        return n instanceof MethodInsnNode m && m.getOpcode() == INVOKEVIRTUAL && direction(m.owner)
                && m.name.equals("ordinal") && m.desc.equals("()I");
    }
    private static Slot field(Class<?> owner, FieldInsnNode f) {
        return f.getOpcode() == GETFIELD && f.owner.equals(Type.getInternalName(owner)) ? new Slot(owner, f.name, f.desc) : null;
    }
    public static Match match(Object component) {
        return match(component, LocationRecorder.activeGeneration());
    }

    static Match match(Object component, long generation) {
        if (component == null || generation == 0) return null;
        var fields = fields(component.getClass(), generation);
        if (fields == null || fields.host == null || fields.side == null) return null;
        try {
            Object host = fields.host.get(component);
            if (host == null || !(fields.side.get(component) instanceof Enum<?> side) || side.ordinal() >= 6) return null;
            var schema = TYPES.get(host.getClass());
            if (schema.generation != generation) return null;
            boolean matched = false;
            for (Step root : schema.readers.values()) {
                Object value = host;
                Step step = root;
                for (int depth = 0; depth < 3; depth++) {
                    if (step.next == null) {
                        Object[] slots = (Object[]) step.field.get(value);
                        if (slots == null || slots.length != 6 || !step.field.type.getComponentType().isInterface() || !step.field.type.getComponentType().isInstance(component)) break;
                        for (int i = 0; i < slots.length; i++) if (slots[i] == component) {
                            if (matched || i != side.ordinal()) return null;
                            matched = true;
                        }
                        break;
                    }
                    value = step.field.get(value);
                    if (value == null || value.getClass() != step.field.type) break;
                    State child = TYPES.get(value.getClass());
                    if (child.generation != generation) break;
                    step = child.readers.get(step.next);
                    if (step == null) break;
                }
            }
            return matched ? new Match(host, side, FaceSlotItems.current(component, generation)) : null;
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }
}
