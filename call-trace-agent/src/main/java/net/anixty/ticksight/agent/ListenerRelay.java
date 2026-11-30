package net.anixty.ticksight.agent;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Structural cases only. A bound handle stored for later is not a dispatch. */
final class ListenerRelay {
    record Forwarder(int receiver, int method) {}

    private static final String METHOD = "Ljava/lang/reflect/Method;";
    private static final String ARGS = "[Ljava/lang/Object;";
    private static final String OBJECT = "Ljava/lang/Object;";

    private ListenerRelay() {}

    static Forwarder forwarder(int access, String descriptor, MethodNode body) {
        if (!descriptor.contains(METHOD) || !descriptor.endsWith(")" + OBJECT)) return null;
        Type[] args = Type.getArgumentTypes(descriptor);
        if (args.length != 3) return null;
        int receiver = -1, method = -1, arguments = -1;
        for (int i = 0; i < args.length; i++) {
            switch (args[i].getDescriptor()) {
                case OBJECT -> receiver = i;
                case METHOD -> method = i;
                case ARGS -> arguments = i;
                default -> { return null; }
            }
        }
        if (receiver < 0 || method < 0 || arguments < 0) return null;
        // Without code this is a candidate for inspection, never an installed probe.
        if (body == null) return new Forwarder(receiver, method);
        if (body.tryCatchBlocks.size() > 1) return null;
        int offset = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        var first = code(body.instructions.getFirst());
        if (load(first, method + offset)) {
            var target = next(first);
            var values = next(target);
            var invoke = next(values);
            if (!load(target, receiver + offset) || !load(values, arguments + offset)
                    || !method(invoke, Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                    "(" + OBJECT + ARGS + ")" + OBJECT) || !returnsReflectiveCall(body, invoke)) return null;
        } else {
            if (!method(first, Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                    "()Ljava/lang/invoke/MethodHandles$Lookup;")) return null;
            var reflected = next(first);
            var unreflect = next(reflected);
            var target = next(unreflect);
            var bind = next(target);
            var values = next(bind);
            var invoke = next(values);
            if (!load(reflected, method + offset) || !method(unreflect, Opcodes.INVOKEVIRTUAL,
                    "java/lang/invoke/MethodHandles$Lookup", "unreflect", "(" + METHOD + ")Ljava/lang/invoke/MethodHandle;")
                    || !load(target, receiver + offset) || !method(bind, Opcodes.INVOKEVIRTUAL,
                    "java/lang/invoke/MethodHandle", "bindTo", "(" + OBJECT + ")Ljava/lang/invoke/MethodHandle;")
                    || !load(values, arguments + offset) || !method(invoke, Opcodes.INVOKEVIRTUAL,
                    "java/lang/invoke/MethodHandle", "invokeWithArguments", "(" + ARGS + ")" + OBJECT)
                    || !body.tryCatchBlocks.isEmpty() || !returns(invoke)) return null;
        }
        return new Forwarder(receiver, method);
    }

    // In a known tick handler, a field is an event container, its no-arg accessor returns
    // a callback, and that very value is immediately invoked with a single reference.
    static MethodInsnNode provider(MethodInsnNode call) {
        if (call.getOpcode() != Opcodes.INVOKEINTERFACE || !call.desc.startsWith("(L")) return null;
        Type[] args = Type.getArgumentTypes(call.desc);
        if (args.length != 1) return null;
        var value = previous(call);
        // Argument may be a local, a static getter, or a getter applied to a local event.
        if (value instanceof MethodInsnNode getter && getter.desc.startsWith("()L")) {
            if (getter.getOpcode() == Opcodes.INVOKESTATIC) value = previous(getter);
            else if ((getter.getOpcode() == Opcodes.INVOKEVIRTUAL || getter.getOpcode() == Opcodes.INVOKEINTERFACE)
                    && previous(getter) != null && previous(getter).getOpcode() == Opcodes.ALOAD) value = previous(previous(getter));
            else return null;
        } else if (value != null && value.getOpcode() == Opcodes.ALOAD) value = previous(value);
        else return null;
        if (!(value instanceof TypeInsnNode cast) || cast.getOpcode() != Opcodes.CHECKCAST || !cast.desc.equals(call.owner)) return null;
        var getter = previous(cast);
        return getter instanceof MethodInsnNode m && (m.getOpcode() == Opcodes.INVOKEINTERFACE || m.getOpcode() == Opcodes.INVOKEVIRTUAL)
                && m.desc.equals("()" + OBJECT) && previous(m) != null && previous(m).getOpcode() == Opcodes.GETSTATIC ? m : null;
    }

    private static boolean method(AbstractInsnNode node, int opcode, String owner, String name, String desc) {
        return node instanceof MethodInsnNode m && m.getOpcode() == opcode && m.owner.equals(owner)
                && m.name.equals(name) && m.desc.equals(desc);
    }

    private static boolean load(AbstractInsnNode node, int slot) {
        return node instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == slot;
    }

    private static boolean returnsReflectiveCall(MethodNode body, AbstractInsnNode call) {
        if (body.tryCatchBlocks.isEmpty()) return returns(call);
        var result = next(call);
        if (result == null || result.getOpcode() != Opcodes.ARETURN) return false;
        var caught = body.tryCatchBlocks.get(0);
        var insns = body.instructions;
        int invoke = insns.indexOf(call);
        if (insns.indexOf(caught.start) > invoke || insns.indexOf(caught.end) <= invoke) return false;
        var handler = code(caught.handler);
        if (handler == null || next(result) != handler) return false;

        // A catch may only propagate the original failure or unwrap Method.invoke's
        // InvocationTargetException. Logging, other work, retry, and alternate returns
        // are outside the delegate call and cannot be charged to the listener.
        if (handler instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) {
            var reload = next(store);
            if (!load(reload, store.var)) return false;
            handler = next(reload);
        }
        if (handler instanceof MethodInsnNode unwrap) {
            if (!"java/lang/reflect/InvocationTargetException".equals(caught.type)
                    || unwrap.getOpcode() != Opcodes.INVOKEVIRTUAL || !unwrap.owner.equals(caught.type)
                    || !(unwrap.name.equals("getCause") || unwrap.name.equals("getTargetException"))
                    || !unwrap.desc.equals("()Ljava/lang/Throwable;")) return false;
            handler = next(unwrap);
        }
        return handler != null && handler.getOpcode() == Opcodes.ATHROW && next(handler) == null;
    }

    private static boolean returns(AbstractInsnNode call) {
        var end = next(call);
        return end != null && end.getOpcode() == Opcodes.ARETURN && next(end) == null;
    }

    private static AbstractInsnNode code(AbstractInsnNode node) {
        while (node != null && node.getOpcode() < 0) node = node.getNext();
        return node;
    }

    private static AbstractInsnNode next(AbstractInsnNode node) { return node == null ? null : code(node.getNext()); }

    private static AbstractInsnNode previous(AbstractInsnNode node) {
        var prev = node == null ? null : node.getPrevious();
        // Do not match across branch targets or stack frames. Line numbers are harmless.
        while (prev != null && prev.getType() == AbstractInsnNode.LINE) prev = prev.getPrevious();
        return prev;
    }
}
