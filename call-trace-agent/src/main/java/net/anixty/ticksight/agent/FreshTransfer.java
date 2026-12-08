package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.util.*;

/** Storage operation objects constructed under a verified node and used again within its batch. */
final class FreshTransfer {
    private static final Set<String> CONTRACTS =
            Set.of(
                    "net/neoforged/neoforge/fluids/capability/IFluidHandler",
                    "net/minecraftforge/fluids/capability/IFluidHandler",
                    "net/neoforged/neoforge/items/IItemHandler",
                    "net/minecraftforge/items/IItemHandler",
                    "net/neoforged/neoforge/energy/IEnergyStorage",
                    "net/minecraftforge/energy/IEnergyStorage");
    private static final Set<String> METHODS =
            Set.of("fill", "drain", "insertItem", "extractItem", "receiveEnergy", "extractEnergy");

    private static final class State {
        volatile boolean candidate, checked;
    }

    private static final ClassValue<State> TYPES =
            new ClassValue<>() {
                @Override
                protected State computeValue(Class<?> c) {
                    return new State();
                }
            };

    static boolean nominate(Class<?> type) {
        if (!FaceSlotHosts.modClass(type)) return false;
        var state = TYPES.get(type);
        if (state.checked) return state.candidate;
        try {
            for (var iface : type.getInterfaces())
                if (CONTRACTS.contains(Type.getInternalName(iface))) {
                    var target = Type.getDescriptor(iface);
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
                                    if (target.equals(desc)
                                            && (access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC))
                                                    == (ACC_PRIVATE | ACC_FINAL))
                                        state.candidate = true;
                                    return null;
                                }
                            });
                }
        } catch (RuntimeException | LinkageError unavailable) {
            state.candidate = false;
        } catch (Error error) {
            AgentSession.propagateUnlessClassLoadRejection(error);
            state.candidate = false;
        }
        state.checked = true;
        return state.candidate;
    }

    static boolean nominated(Class<?> c) {
        return c != null && TYPES.get(c).candidate;
    }

    static Set<String> operations(ClassNode klass) {
        if (!"java/lang/Object".equals(klass.superName)) return Set.of();
        String iface = null;
        for (String i : klass.interfaces)
            if (CONTRACTS.contains(i)) {
                if (iface != null) return Set.of();
                iface = i;
            }
        if (iface == null) return Set.of();
        String desc = "L" + iface + ";";
        FieldNode field = null;
        for (FieldNode f : klass.fields)
            if (desc.equals(f.desc)
                    && (f.access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC))
                            == (ACC_PRIVATE | ACC_FINAL)) {
                if (field != null) return Set.of();
                field = f;
            }
        if (field == null) return Set.of();
        var ops = new HashSet<String>();
        String ctor = null;
        for (MethodNode m : klass.methods) {
            if (m.name.equals("<init>")) {
                if (ctor != null
                        || !m.desc.startsWith("(" + desc)
                        || !assigns(m, klass.name, field)) return Set.of();
                ctor = m.name + m.desc;
            } else if (METHODS.contains(m.name)
                    && (m.access & (ACC_PUBLIC | ACC_STATIC | ACC_BRIDGE)) == ACC_PUBLIC
                    && forwards(m, klass.name, iface, field)) ops.add(m.name + m.desc);
        }
        if (ctor == null || ops.isEmpty()) return Set.of();
        ops.add(ctor);
        return Set.copyOf(ops);
    }

    private static boolean assigns(MethodNode m, String owner, FieldNode field) {
        if (!m.tryCatchBlocks.isEmpty() || m.instructions.size() > 96) return false;
        boolean assigned = false;
        for (var n : m.instructions) {
            int op = n.getOpcode();
            if (op < 0 || op == RETURN || op >= ILOAD && op <= ALOAD) continue;
            if (n instanceof MethodInsnNode c
                    && op == INVOKESPECIAL
                    && c.owner.equals("java/lang/Object")
                    && c.name.equals("<init>")
                    && c.desc.equals("()V")) continue;
            if (n instanceof FieldInsnNode f && op == PUTFIELD && f.owner.equals(owner)) {
                if (f.name.equals(field.name)) {
                    var a = previous(n);
                    if (assigned || !aload(a, 1) || !aload(previous(a), 0)) return false;
                    assigned = true;
                }
                continue;
            }
            return false;
        }
        return assigned;
    }

    private static boolean forwards(MethodNode m, String owner, String iface, FieldNode field) {
        if (!m.tryCatchBlocks.isEmpty() || m.instructions.size() > 128) return false;
        int calls = 0;
        for (var n : m.instructions) {
            if (!(n instanceof MethodInsnNode c)) {
                int op = n.getOpcode();
                if (op < 0
                        || op >= ACONST_NULL && op <= LDC
                        || op >= ILOAD && op <= ALOAD
                        || op >= IRETURN && op <= RETURN) continue;
                if (n instanceof FieldInsnNode f
                        && (op == GETFIELD && f.owner.equals(owner)
                                || op == GETSTATIC && f.desc.equals("L" + f.owner + ";"))) continue;
                if (n instanceof JumpInsnNode j
                        && (op == IFEQ || op == IFNE || op == GOTO)
                        && m.instructions.indexOf(j.label) > m.instructions.indexOf(j)) continue;
                return false;
            }
            if (c.getOpcode() != INVOKEINTERFACE
                    || !c.owner.equals(iface)
                    || !c.name.equals(m.name)
                    || !c.desc.equals(m.desc)) return false;
            var args = Type.getArgumentTypes(m.desc);
            int slot = 1;
            for (var t : args) slot += t.getSize();
            var a = previous(n);
            for (int i = args.length - 1; i >= 0; i--) {
                slot -= args[i].getSize();
                if (!(a instanceof VarInsnNode v)
                        || v.var != slot
                        || v.getOpcode() != args[i].getOpcode(ILOAD)) return false;
                a = previous(a);
            }
            if (!(a instanceof FieldInsnNode f)
                    || f.getOpcode() != GETFIELD
                    || !f.owner.equals(owner)
                    || !f.name.equals(field.name)
                    || !f.desc.equals(field.desc)
                    || !aload(previous(a), 0)) return false;
            calls++;
        }
        return calls == 1;
    }

    static void markReturn(MethodNode m, String owner, long generation, Handle gate) {
        for (var n : m.instructions.toArray())
            if (n.getOpcode() == RETURN) {
                var p = new InsnList();
                p.add(new LdcInsnNode(generation));
                p.add(new LdcInsnNode(LocationRecorder.FRESH_TRANSFER));
                p.add(new VarInsnNode(ALOAD, 0));
                p.add(new LdcInsnNode(Type.getObjectType(owner)));
                p.add(new InsnNode(ACONST_NULL));
                p.add(new InsnNode(ACONST_NULL));
                p.add(
                        new InvokeDynamicInsnNode(
                                "locationOperation",
                                "(JILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)J",
                                gate));
                p.add(new InsnNode(POP2));
                m.instructions.insertBefore(n, p);
            }
    }

    private static AbstractInsnNode previous(AbstractInsnNode n) {
        if (n == null) return null;
        do {
            n = n.getPrevious();
        } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static boolean aload(AbstractInsnNode n, int slot) {
        return n instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == slot;
    }

    private FreshTransfer() {}
}
