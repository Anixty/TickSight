package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * Joins an emptiness guard, its work method, and that work's notification loops on the same field.
 */
final class SubscriberRules {
    static final String MULTIMAP = "com/google/common/collect/Multimap";

    record Field(String owner, String name, String desc) {}

    record Reader(
            String name,
            String desc,
            String entry,
            String hostGetter,
            String hostDesc,
            String contract) {}

    record Guard(String method, String work, Field registry, String empty, List<Reader> readers) {}

    record Source(Field field, boolean keyed, boolean identitySet) {}

    record Tables(
            Map<String, Set<Field>> guards,
            Map<String, Source> readers,
            Map<String, Field> getters) {}

    static List<Guard> guards(ClassNode c) {
        var result = new ArrayList<Guard>();
        for (MethodNode m : c.methods) {
            if (!m.desc.equals("()V")
                    || m.name.startsWith("<")
                    || (m.access & ACC_STATIC) != 0
                    || !m.tryCatchBlocks.isEmpty()) continue;
            var a = code(m);
            if (a.size() < 7
                    || a.size() > 14
                    || !var(a.get(0), ALOAD, 0)
                    || !(a.get(1) instanceof FieldInsnNode reg)
                    || !field(c, reg)
                    || !(a.get(2) instanceof MethodInsnNode empty)
                    || empty.getOpcode() != INVOKEVIRTUAL
                    || !reg.desc.equals("L" + empty.owner + ";")
                    || !empty.desc.equals("()Z")
                    || !(a.get(3) instanceof JumpInsnNode test)
                    || test.getOpcode() != IFNE && test.getOpcode() != IFEQ) continue;
            int taken = a.indexOf(real(test.label));
            int populated = test.getOpcode() == IFEQ ? taken : 4,
                    missing = test.getOpcode() == IFEQ ? 4 : taken;
            if (populated < 4
                    || populated + 2 >= a.size()
                    || missing < 4
                    || !var(a.get(populated), ALOAD, 0)
                    || !(a.get(populated + 1) instanceof MethodInsnNode work)
                    || !self(work, c.name)
                    || !work.desc.equals("()V")
                    || !returns(a.get(populated + 2))) continue;
            // The empty path may set a dirty flag, then returns. It cannot reach the populated
            // path.
            if (missing + 3 < a.size()
                    && var(a.get(missing), ALOAD, 0)
                    && a.get(missing + 1).getOpcode() == ICONST_1
                    && a.get(missing + 2) instanceof FieldInsnNode f
                    && f.getOpcode() == PUTFIELD
                    && f.owner.equals(c.name)
                    && f.desc.equals("Z")) missing += 3;
            if (!returns(a.get(missing))) continue;
            MethodNode body = privateMethod(c, work);
            if (body == null) continue;
            for (var n : body.instructions) {
                if (!(n instanceof MethodInsnNode call)
                        || !self(call, c.name)
                        || !call.desc.endsWith(")V")) continue;
                var previous = prev(call);
                boolean localArguments = true;
                Type[] args = Type.getArgumentTypes(call.desc);
                for (int i = args.length - 1; i >= 0; i--) {
                    if (!(previous instanceof VarInsnNode v)
                            || v.getOpcode() != args[i].getOpcode(ILOAD)) {
                        localArguments = false;
                        break;
                    }
                    previous = prev(previous);
                }
                if (!localArguments || !var(previous, ALOAD, 0)) continue;
                MethodNode target = privateMethod(c, call);
                List<Reader> readers = target == null ? List.of() : loops(target, reg);
                if (readers.isEmpty()) continue;
                var guard = new Guard(m.name, work.name, ref(reg), empty.name, readers);
                if (!result.contains(guard)) result.add(guard);
            }
        }
        return List.copyOf(result);
    }

    private static List<Reader> loops(MethodNode m, FieldInsnNode reg) {
        if (!m.tryCatchBlocks.isEmpty() || m.instructions.size() > 200) return List.of();
        var a = code(m);
        var result = new ArrayList<Reader>();
        int i = 0;
        while (i + 18 < a.size()) {
            if (!var(a.get(i++), ALOAD, 0)
                    || !(a.get(i++) instanceof FieldInsnNode f)
                    || f.getOpcode() != GETFIELD
                    || !ref(f).equals(ref(reg))) return List.of();
            int before = i;
            if (a.get(i).getOpcode() == ALOAD) i++;
            if (!(a.get(i++) instanceof MethodInsnNode get)
                    || get.getOpcode() != INVOKEVIRTUAL
                    || !reg.desc.equals("L" + get.owner + ";")
                    || !collectionReturn(get.desc)
                    || Type.getArgumentTypes(get.desc).length != i - before - 1
                    || !inv(a.get(i++), "iterator", "()Ljava/util/Iterator;")) return List.of();
            int iter = slot(a.get(i++), ASTORE);
            int head = i;
            if (iter < 1
                    || !var(a.get(i++), ALOAD, iter)
                    || !iterator(a.get(i++), "hasNext", "()Z")
                    || !(a.get(i++) instanceof JumpInsnNode finish)
                    || finish.getOpcode() != IFEQ
                    || !var(a.get(i++), ALOAD, iter)
                    || !iterator(a.get(i++), "next", "()Ljava/lang/Object;")
                    || !(a.get(i++) instanceof TypeInsnNode entry)
                    || entry.getOpcode() != CHECKCAST) return List.of();
            int local = slot(a.get(i++), ASTORE);
            if (local < 1
                    || local == iter
                    || !var(a.get(i++), ALOAD, local)
                    || !(a.get(i++) instanceof MethodInsnNode host)
                    || host.getOpcode() != INVOKEVIRTUAL
                    || !host.owner.equals(entry.desc)
                    || !host.desc.startsWith("()L")) return List.of();
            String contract = Type.getReturnType(host.desc).getInternalName();
            if (a.get(i) instanceof TypeInsnNode cast && cast.getOpcode() == CHECKCAST) {
                contract = cast.desc;
                i++;
            }
            int arguments = i;
            while (i < a.size() && a.get(i) instanceof VarInsnNode) i++;
            if (i + 2 >= a.size()
                    || !(a.get(i++) instanceof MethodInsnNode notify)
                    || notify.getOpcode() != INVOKEINTERFACE
                    || !notify.owner.equals(contract)
                    || !notify.desc.endsWith(")V")) return List.of();
            Type[] args = Type.getArgumentTypes(notify.desc);
            if (args.length != i - arguments - 1) return List.of();
            for (int n = 0; n < args.length; n++)
                if (a.get(arguments + n).getOpcode() != args[n].getOpcode(ILOAD)) return List.of();
            if (!(a.get(i++) instanceof JumpInsnNode repeat)
                    || repeat.getOpcode() != GOTO
                    || real(repeat.label) != a.get(head)
                    || real(finish.label) != a.get(i)) return List.of();
            result.add(new Reader(get.name, get.desc, entry.desc, host.name, host.desc, contract));
        }
        return i == a.size() - 1 && a.get(i).getOpcode() == RETURN
                ? List.copyOf(result)
                : List.of();
    }

    static Tables tables(ClassNode c) {
        var guards = new HashMap<String, Set<Field>>();
        var readers = new HashMap<String, Source>();
        var getters = new HashMap<String, Field>();
        for (var m : c.methods) {
            if (m.name.startsWith("<")
                    || (m.access & ACC_STATIC) != 0
                    || !m.tryCatchBlocks.isEmpty()
                    || m.instructions.size() > 40) continue;
            var a = code(m);
            if (a.size() < 3
                    || !var(a.get(0), ALOAD, 0)
                    || !(a.get(1) instanceof FieldInsnNode f)
                    || !field(c, f)) continue;
            if (a.size() == 3 && a.get(2).getOpcode() == ARETURN && m.desc.startsWith("()L")) {
                getters.put(m.name + m.desc, ref(f));
                if (collectionReturn(m.desc) && container(f.desc))
                    readers.put(m.name + m.desc, new Source(ref(f), false, identitySet(c, f)));
            }
            if (collectionReturn(m.desc)
                    && (a.size() == 5 || a.size() == 6)
                    && var(a.get(2), ALOAD, 1)
                    && a.get(3) instanceof MethodInsnNode g
                    && g.getOpcode() == INVOKEINTERFACE
                    && g.name.equals("get")
                    && f.desc.equals("L" + g.owner + ";")
                    && (g.owner.equals(MULTIMAP) || g.owner.equals("java/util/Map"))
                    && (g.desc.equals("(Ljava/lang/Object;)Ljava/util/Collection;")
                            || g.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;"))
                    && (a.size() == 5 || a.get(4).getOpcode() == CHECKCAST)
                    && a.get(a.size() - 1).getOpcode() == ARETURN)
                readers.put(m.name + m.desc, new Source(ref(f), true, false));
            if (!m.desc.equals("()Z")) continue;
            var set = new HashSet<Field>();
            int i = 0;
            if (a.size() == 4 && emptyField(c, a, 0, set) && a.get(3).getOpcode() == IRETURN)
                guards.put(m.name, Set.copyOf(set));
            else {
                while (i + 7 < a.size()
                        && emptyField(c, a, i, set)
                        && a.get(i + 3) instanceof JumpInsnNode j
                        && j.getOpcode() == IFEQ
                        && real(j.label) == a.get(a.size() - 2)) i += 4;
                if (i == a.size() - 4
                        && !set.isEmpty()
                        && a.get(i).getOpcode() == ICONST_1
                        && a.get(i + 1) instanceof JumpInsnNode j
                        && j.getOpcode() == GOTO
                        && real(j.label) == a.get(i + 3)
                        && a.get(i + 2).getOpcode() == ICONST_0
                        && a.get(i + 3).getOpcode() == IRETURN) guards.put(m.name, Set.copyOf(set));
            }
        }
        return new Tables(Map.copyOf(guards), Map.copyOf(readers), Map.copyOf(getters));
    }

    private static boolean emptyField(
            ClassNode c, List<AbstractInsnNode> a, int i, Set<Field> set) {
        if (!var(a.get(i), ALOAD, 0)
                || !(a.get(i + 1) instanceof FieldInsnNode f)
                || !field(c, f)
                || !container(f.desc)
                || !(a.get(i + 2) instanceof MethodInsnNode g)
                || !f.desc.equals("L" + g.owner + ";")
                || !inv(g, "isEmpty", "()Z")) return false;
        set.add(ref(f));
        return true;
    }

    private static boolean identitySet(ClassNode c, FieldInsnNode f) {
        boolean found = false;
        for (var m : c.methods)
            for (var n : m.instructions) {
                if (!(n instanceof FieldInsnNode p)
                        || p.getOpcode() != PUTFIELD
                        || !ref(p).equals(ref(f))) continue;
                if (!m.name.equals("<init>")
                        || !(prev(p) instanceof MethodInsnNode make)
                        || make.getOpcode() != INVOKESTATIC
                        || !make.owner.equals("com/google/common/collect/Sets")
                        || !make.name.equals("newIdentityHashSet")
                        || !make.desc.equals("()Ljava/util/Set;")) return false;
                // A branch target at the store could supply a different SetFromMap with a
                // custom backing map. Require an uninterrupted factory-result-to-field edge.
                for (var edge = make.getNext(); edge != p; edge = edge.getNext())
                    if (edge instanceof LabelNode) return false;
                found = true;
            }
        return found;
    }

    static MethodInsnNode guardedWork(MethodNode m, Guard guard) {
        for (var n : m.instructions)
            if (n instanceof MethodInsnNode c
                    && self(c, guard.registry.owner)
                    && c.name.equals(guard.work)
                    && c.desc.equals("()V")) return c;
        return null;
    }

    private static MethodNode privateMethod(ClassNode c, MethodInsnNode target) {
        for (var m : c.methods)
            if (m.name.equals(target.name)
                    && m.desc.equals(target.desc)
                    && (m.access & ACC_PRIVATE) != 0) return m;
        return null;
    }

    private static boolean returns(AbstractInsnNode n) {
        return n.getOpcode() == RETURN
                || n instanceof JumpInsnNode j
                        && j.getOpcode() == GOTO
                        && real(j.label).getOpcode() == RETURN;
    }

    private static boolean self(MethodInsnNode c, String owner) {
        return c.owner.equals(owner)
                && (c.getOpcode() == INVOKEVIRTUAL || c.getOpcode() == INVOKESPECIAL);
    }

    private static boolean iterator(AbstractInsnNode n, String name, String desc) {
        return inv(n, name, desc) && ((MethodInsnNode) n).owner.equals("java/util/Iterator");
    }

    private static boolean inv(AbstractInsnNode n, String name, String desc) {
        return n instanceof MethodInsnNode m
                && m.getOpcode() == INVOKEINTERFACE
                && m.name.equals(name)
                && m.desc.equals(desc);
    }

    private static boolean collectionReturn(String desc) {
        return desc.endsWith(")Ljava/util/Collection;")
                || desc.endsWith(")Ljava/util/Set;")
                || desc.endsWith(")Ljava/util/List;");
    }

    private static boolean container(String desc) {
        return desc.equals("Ljava/util/Set;")
                || desc.equals("Ljava/util/Collection;")
                || desc.equals("Ljava/util/List;")
                || desc.equals("Ljava/util/Map;")
                || desc.equals("L" + MULTIMAP + ";");
    }

    private static boolean field(ClassNode c, FieldInsnNode f) {
        return f.getOpcode() == GETFIELD
                && f.owner.equals(c.name)
                && c.fields.stream()
                        .anyMatch(
                                x ->
                                        x.name.equals(f.name)
                                                && x.desc.equals(f.desc)
                                                && (x.access & (ACC_STATIC | ACC_FINAL))
                                                        == ACC_FINAL);
    }

    private static Field ref(FieldInsnNode f) {
        return new Field(f.owner, f.name, f.desc);
    }

    private static List<AbstractInsnNode> code(MethodNode m) {
        var list = new ArrayList<AbstractInsnNode>();
        for (var n : m.instructions) if (n.getOpcode() >= 0) list.add(n);
        return list;
    }

    private static int slot(AbstractInsnNode n, int op) {
        return n instanceof VarInsnNode v && v.getOpcode() == op ? v.var : -1;
    }

    private static boolean var(AbstractInsnNode n, int op, int v) {
        return slot(n, op) == v;
    }

    private static AbstractInsnNode real(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    private static AbstractInsnNode prev(AbstractInsnNode n) {
        n = n.getPrevious();
        while (n != null && n.getOpcode() < 0) n = n.getPrevious();
        return n;
    }

    private SubscriberRules() {}
}
