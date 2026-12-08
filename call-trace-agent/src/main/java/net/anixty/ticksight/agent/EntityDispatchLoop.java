package net.anixty.ticksight.agent;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** The current iterator element (or its weak referent) is handed to one static callback. */
final class EntityDispatchLoop {
    private static final String ITERATOR = "java/util/Iterator";
    private static final String NEXT = "()Ljava/lang/Object;";
    private static final Handle BOOTSTRAP = new Handle(H_INVOKESTATIC, Type.getInternalName(DispatchGate.class),
            "bootstrapEntityDispatch", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "JLjava/lang/invoke/MethodHandle;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);

    private EntityDispatchLoop() {}

    static boolean candidate(int access, String desc) {
        return (access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT)) == ACC_STATIC && switch (desc) {
            case "(Lnet/minecraft/world/level/Level;)V", "(Lnet/minecraft/server/level/ServerLevel;)V",
                 "(Lnet/minecraft/class_1937;)V", "(Lnet/minecraft/class_3218;)V" -> true;
            default -> false;
        };
    }

    static List<MethodInsnNode> sites(MethodNode method) {
        if (!candidate(method.access, method.desc) || !method.tryCatchBlocks.isEmpty() || method.instructions.size() > 1024)
            return List.of();
        for (var n : method.instructions) {
            if (writes(n, 0) || n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode
                    || n.getOpcode() == JSR || n.getOpcode() == RET) return List.of();
        }
        var result = new ArrayList<MethodInsnNode>();
        for (var n : method.instructions) {
            if (n instanceof MethodInsnNode call && call.getOpcode() == INVOKESTATIC
                    && call.desc.startsWith("(L") && call.desc.endsWith(";)V") && Type.getArgumentTypes(call.desc).length == 1
                    && previous(n) instanceof VarInsnNode use && use.getOpcode() == ALOAD && use.var != 0
                    && proves(method, use, call)) result.add(call);
        }
        return result;
    }

    private static boolean proves(MethodNode method, VarInsnNode use, MethodInsnNode call) {
        // Find the reaching store along this straight-line slice. Reject writes through the second
        // slot of a long/double as well; the JVM can reuse a local between loop iterations.
        AbstractInsnNode store = previous(use);
        while (store != null && !writes(store, use.var)) store = previous(store);
        if (!(store instanceof VarInsnNode v) || v.getOpcode() != ASTORE || v.var != use.var) return false;
        var cast = previous(store);
        if (!(cast instanceof TypeInsnNode t) || cast.getOpcode() != CHECKCAST
                || !call.desc.equals("(L" + t.desc + ";)V")) return false;
        var producer = previous(cast);
        if (invokes(producer, INVOKEVIRTUAL, "java/lang/ref/WeakReference", "get", NEXT)) {
            var weak = previous(producer);
            if (weak instanceof VarInsnNode load && load.getOpcode() == ALOAD) {
                var save = previous(weak);
                if (!local(save, ASTORE, load.var) || load.var == 0) return false;
                weak = previous(save);
            }
            if (!(weak instanceof TypeInsnNode ref) || ref.getOpcode() != CHECKCAST
                    || !ref.desc.equals("java/lang/ref/WeakReference")) return false;
            producer = previous(weak);
        }
        if (!invokes(producer, INVOKEINTERFACE, ITERATOR, "next", NEXT)) return false;
        var iter = previous(producer);
        if (!(iter instanceof VarInsnNode it) || it.getOpcode() != ALOAD) return false;
        var test = previous(iter);
        if (!(test instanceof JumpInsnNode done) || done.getOpcode() != IFEQ) return false;
        var hasNext = previous(test);
        var head = previous(hasNext);
        if (!invokes(hasNext, INVOKEINTERFACE, ITERATOR, "hasNext", "()Z") || !local(head, ALOAD, it.var)) return false;

        var code = method.instructions;
        int header = code.indexOf(head), exit = code.indexOf(done.label);
        if (code.indexOf(call) >= exit) return false;
        boolean repeats = false;
        for (var n : code) if (n instanceof JumpInsnNode j) {
            var target = executable(j.label);
            if (target == null) return false;
            int to = code.indexOf(target), from = code.indexOf(n);
            if (to == header && from > code.indexOf(call) && from < exit && n.getOpcode() == GOTO) repeats = true;
            if (to > header && to < exit && (from < header || from >= exit || to <= code.indexOf(store)
                    || to <= from || target == call)) return false;
        }
        return repeats;
    }

    static void wrap(MethodNode method, List<MethodInsnNode> sites, long generation) {
        for (var call : sites) {
            var original = new Handle(H_INVOKESTATIC, call.owner, call.name, call.desc, call.itf);
            String desc = "(" + Type.getArgumentTypes(call.desc)[0].getDescriptor() + method.desc.substring(1);
            method.instructions.insertBefore(call, new VarInsnNode(ALOAD, 0));
            method.instructions.set(call, new InvokeDynamicInsnNode(call.name, desc, BOOTSTRAP, generation, original,
                    call.owner.replace('/', '.') + "#" + call.name));
        }
    }

    private static boolean writes(AbstractInsnNode n, int slot) {
        if (n instanceof IincInsnNode i) return i.var == slot;
        if (!(n instanceof VarInsnNode v) || v.getOpcode() < ISTORE || v.getOpcode() > ASTORE) return false;
        return v.var == slot || v.var + 1 == slot && (v.getOpcode() == LSTORE || v.getOpcode() == DSTORE);
    }

    private static boolean local(AbstractInsnNode n, int opcode, int slot) {
        return n instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == slot;
    }

    private static boolean invokes(AbstractInsnNode n, int opcode, String owner, String name, String desc) {
        return n instanceof MethodInsnNode m && m.getOpcode() == opcode && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    private static AbstractInsnNode previous(AbstractInsnNode n) {
        if (n != null) do { n = n.getPrevious(); } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static AbstractInsnNode executable(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }
}
