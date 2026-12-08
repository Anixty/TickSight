package net.anixty.ticksight.agent;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Classfile evidence for a fresh private final helper of a component or a block entity. */
final class OwnedFaceMembers {
    private record Slot(String name, String descriptor) {}
    private static final class State { volatile Schema current; }
    private static final class Schema {
        final long generation;
        final List<Slot> slots;
        volatile List<Member> resolved;
        Schema(long generation, List<Slot> slots) { this.generation = generation; this.slots = slots; }
    }
    private static final ClassValue<State> TYPES = new ClassValue<>() {
        @Override protected State computeValue(Class<?> type) { return new State(); }
    };

    static final class Member {
        private final Field field;
        private final State state;
        private final Schema schema;
        private Member(Field field, State state, Schema schema) {
            this.field = field;
            this.state = state;
            this.schema = schema;
        }
        Class<?> type() { return field.getType(); }
        Object read(Object parent) {
            if (state.current != schema || parent == null || parent.getClass() != field.getDeclaringClass()) return null;
            try {
                Object value = field.get(parent);
                return value != null && value.getClass() == type() && state.current == schema ? value : null;
            } catch (IllegalAccessException | RuntimeException | LinkageError unavailable) { return null; }
        }
        boolean stillReferences(Object parent, Object child) { return child != null && read(parent) == child; }
    }

    /** Called with the JVM's bytes. No game-field reflection or nested class loading inside a transformer. */
    static boolean isDeviceClass(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (LocationSymbols.type(Type.getInternalName(c)).equals("net/minecraft/world/level/block/entity/BlockEntity")) return true;
        }
        return false;
    }

    static boolean hasMembers(Class<?> type, long generation) {
        var s = TYPES.get(type).current;
        return s != null && s.generation == generation && !s.slots.isEmpty();
    }

    static boolean inspect(Class<?> actualClass, ClassNode klass, long generation) {
        if (actualClass == null) return false;
        List<Slot> slots = new ArrayList<>();
        boolean device = isDeviceClass(actualClass);
        if (generation != 0 && klass.name.equals(Type.getInternalName(actualClass)) && !actualClass.isInterface()) {
            for (FieldNode field : klass.fields) {
                if ((field.access & (ACC_STATIC | ACC_PRIVATE | ACC_FINAL)) != (ACC_PRIVATE | ACC_FINAL)
                        || Type.getType(field.desc).getSort() != Type.OBJECT) continue;
                String nested = Type.getType(field.desc).getInternalName();
                if (klass.innerClasses.stream().noneMatch(inner -> klass.name.equals(inner.outerName)
                        && nested.equals(inner.name) && inner.innerName != null)
                        && !(device && exposesField(klass, field))) continue;
                if (freshInConstructors(klass, field, nested)) slots.add(new Slot(field.name, field.desc));
                if (slots.size() > 8) { slots.clear(); break; }
            }
        }
        var state = TYPES.get(actualClass);
        Schema previous = state.current;
        if (previous == null || previous.generation != generation || !previous.slots.equals(slots))
            state.current = new Schema(generation, List.copyOf(slots));
        return !slots.isEmpty();
    }

    /** Resolve only granted fields, outside transformation. The class cache retains no game instances. */
    static List<Member> members(Class<?> actualClass, long generation) {
        if (actualClass == null || generation == 0) return List.of();
        var state = TYPES.get(actualClass);
        var schema = state.current;
        if (schema == null || schema.generation != generation || schema.slots.isEmpty()) return List.of();
        List<Member> known = schema.resolved;
        if (known == null) {
            var members = new ArrayList<Member>();
            for (Slot slot : schema.slots) {
                try {
                    Field field = actualClass.getDeclaredField(slot.name);
                    Class<?> nested = field.getType();
                    if ((nested.getDeclaringClass() == actualClass || isDeviceClass(actualClass)
                            && nested.getClassLoader() == actualClass.getClassLoader()) && !nested.isInterface()
                            && Modifier.isPrivate(field.getModifiers()) && Modifier.isFinal(field.getModifiers())
                            && !Modifier.isStatic(field.getModifiers()) && slot.descriptor.equals(Type.getDescriptor(nested))
                            && field.trySetAccessible()) members.add(new Member(field, state, schema));
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    // This field cannot contribute a member.
                } catch (Error error) { AgentSession.propagateUnlessClassLoadRejection(error); }
            }
            schema.resolved = known = List.copyOf(members);
        }
        return state.current == schema ? known : List.of();
    }

    private static boolean exposesField(ClassNode owner, FieldNode field) {
        for (MethodNode m : owner.methods) {
            if ((m.access & (ACC_PUBLIC | ACC_STATIC | ACC_BRIDGE)) != ACC_PUBLIC
                    || !m.desc.equals("()" + field.desc) || !m.tryCatchBlocks.isEmpty()) continue;
            var ret = m.instructions.getLast();
            while (ret != null && ret.getOpcode() < 0) ret = ret.getPrevious();
            if (ret == null || ret.getOpcode() != ARETURN || !(previous(ret) instanceof FieldInsnNode read)
                    || read.getOpcode() != GETFIELD || !read.owner.equals(owner.name) || !read.name.equals(field.name)
                    || !read.desc.equals(field.desc)) continue;
            var self = previous(read);
            if (self instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == 0 && previous(self) == null) return true;
        }
        return false;
    }

    private static boolean freshInConstructors(ClassNode klass, FieldNode slot, String nested) {
        boolean found = false;
        for (MethodNode m : klass.methods) {
            boolean ctor = m.name.equals("<init>");
            if (ctor && (!m.tryCatchBlocks.isEmpty() || m.instructions.size() > 2048)) return false;
            boolean wrote = false;
            for (var n = m.instructions.getFirst(); n != null; n = n.getNext()) {
                if (ctor && (n instanceof JumpInsnNode || n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode
                        || n.getOpcode() == RETURN && !wrote
                        || n instanceof VarInsnNode v && v.var == 0 && v.getOpcode() >= ISTORE && v.getOpcode() <= ASTORE
                        || n.getOpcode() == RET || n instanceof IincInsnNode i && i.var == 0)) return false;
                if (n instanceof FieldInsnNode f && f.getOpcode() == PUTFIELD && klass.name.equals(f.owner)
                        && slot.name.equals(f.name) && slot.desc.equals(f.desc)) {
                    if (!ctor || wrote || !freshStore(f, nested)) return false;
                    wrote = true;
                }
            }
            if (ctor && !wrote) return false;
            found |= wrote;
        }
        return found;
    }

    private static boolean freshStore(FieldInsnNode store, String nested) {
        var n = previous(store);
        if (!(n instanceof MethodInsnNode init) || init.getOpcode() != INVOKESPECIAL || !"<init>".equals(init.name)
                || !nested.equals(init.owner)) return false;
        n = previous(n);
        // Each constructor argument must be a single push. Nothing can consume, duplicate or replace
        // the uninitialized reference or the outer this beneath it before the constructor call.
        for (int args = Type.getArgumentTypes(init.desc).length; args > 0; args--) {
            if (!singleArgument(n)) return false;
            n = previous(n);
        }
        if (n == null || n.getOpcode() != DUP) return false;
        if (!(previous(n) instanceof TypeInsnNode alloc) || alloc.getOpcode() != NEW || !nested.equals(alloc.desc)) return false;
        return previous(alloc) instanceof VarInsnNode parent && parent.getOpcode() == ALOAD && parent.var == 0;
    }

    private static boolean singleArgument(AbstractInsnNode n) {
        if (n == null) return false;
        int op = n.getOpcode();
        return op >= ACONST_NULL && op <= LDC || op >= ILOAD && op <= ALOAD || op == GETSTATIC
                || n instanceof MethodInsnNode call && op == INVOKESTATIC && call.desc.startsWith("()")
                        && Type.getReturnType(call.desc).getSort() != Type.VOID;
    }

    private static AbstractInsnNode previous(AbstractInsnNode n) {
        do { n = n.getPrevious(); } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private OwnedFaceMembers() {}
}
