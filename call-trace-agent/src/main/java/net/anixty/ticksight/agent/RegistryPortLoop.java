package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.Arrays;

/** A single-entry enhanced-for body which reads its own element's direction. */
final class RegistryPortLoop {
    private record Loop(
            AbstractInsnNode header, AbstractInsnNode exit, VarInsnNode store, String type) {}

    private RegistryPortLoop() {}

    static boolean wrap(MethodNode method, String operation, long generation, Handle gate) {
        return wrap(method, operation, generation, gate, false);
    }

    static boolean wrapPositions(
            MethodNode method, String operation, long generation, Handle gate) {
        return PositionedNodes.batch(method.access, method.desc)
                && wrap(method, operation, generation, gate, true);
    }

    private static boolean wrap(
            MethodNode method, String operation, long generation, Handle gate, boolean positions) {
        if (method.name.startsWith("<")
                || !positions && !method.tryCatchBlocks.isEmpty()
                || method.maxLocals > 200
                || method.instructions.size() > 4000) return false;
        var loops = new ArrayList<Loop>();
        for (var n : method.instructions)
            if (iterator(n, "hasNext", "()Z")) {
                var jump = next(n);
                var recv = next(jump);
                var call = next(recv);
                var cast = next(call);
                var store = next(cast);
                if (!(jump instanceof JumpInsnNode stop)
                        || stop.getOpcode() != IFEQ
                        || !(recv instanceof VarInsnNode it)
                        || it.getOpcode() != ALOAD
                        || !iterator(call, "next", "()Ljava/lang/Object;")
                        || !(cast instanceof TypeInsnNode t)
                        || t.getOpcode() != CHECKCAST
                        || !(store instanceof VarInsnNode element)
                        || element.getOpcode() != ASTORE) continue;
                var header = n.getPrevious();
                while (header != null && header.getOpcode() < 0) header = header.getPrevious();
                if (!(header instanceof VarInsnNode first)
                        || first.getOpcode() != ALOAD
                        || first.var != it.var) continue;
                var candidate = new Loop(header, real(stop.label), element, t.desc);
                if (candidate.exit == null || !valid(method, candidate, positions)) continue;
                if (!loops.isEmpty()
                        && (!positions
                                || method.instructions.indexOf(loops.get(loops.size() - 1).exit)
                                        > method.instructions.indexOf(header))) return false;
                loops.add(candidate);
            }
        if (loops.isEmpty()) return false;
        int token = method.maxLocals;
        var exits = new ArrayList<AbstractInsnNode>();
        for (var n : method.instructions) {
            if (n instanceof FrameNode f) {
                if (f.type != F_NEW) return false;
            }
            if (n.getOpcode() >= IRETURN
                    && n.getOpcode() <= RETURN
                    && loops.stream().noneMatch(loop -> loop.exit == n)) exits.add(n);
        }
        for (var n : method.instructions)
            if (n instanceof FrameNode f) {
                var locals = new ArrayList<Object>(f.local);
                int width = 0;
                for (Object o : locals) width += LONG.equals(o) || DOUBLE.equals(o) ? 2 : 1;
                while (width++ < token) locals.add(TOP);
                locals.add(LONG);
                f.local = locals;
            }
        LabelNode start = new LabelNode(), handler = new LabelNode();
        var init = new InsnList();
        init.add(new InsnNode(LCONST_0));
        init.add(new VarInsnNode(LSTORE, token));
        init.add(start);
        method.instructions.insert(init);
        for (var n : exits)
            method.instructions.insertBefore(n, close(token, generation, gate, false));
        for (var loop : loops) {
            method.instructions.insertBefore(loop.header, close(token, generation, gate, true));
            method.instructions.insertBefore(loop.exit, close(token, generation, gate, true));
            var open = new InsnList();
            open.add(new LdcInsnNode(generation));
            open.add(
                    new LdcInsnNode(
                            positions
                                    ? LocationRecorder.POSITIONED_NODE
                                    : LocationRecorder.REGISTRY_PORT));
            if (positions) {
                open.add(new VarInsnNode(ALOAD, 0));
                open.add(new VarInsnNode(ALOAD, 1));
                open.add(new VarInsnNode(ALOAD, loop.store.var));
            } else {
                open.add(new VarInsnNode(ALOAD, loop.store.var));
                open.add(new InsnNode(ACONST_NULL));
                open.add(new InsnNode(ACONST_NULL));
            }
            open.add(new LdcInsnNode(operation));
            open.add(
                    new InvokeDynamicInsnNode(
                            "locationOperation",
                            "(JILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)J",
                            gate));
            open.add(new VarInsnNode(LSTORE, token));
            method.instructions.insert(loop.store, open);
        }
        method.instructions.add(handler);
        Object[] locals = new Object[token + 1];
        Arrays.fill(locals, TOP);
        locals[token] = LONG;
        method.instructions.add(
                new FrameNode(
                        F_NEW, locals.length, locals, 1, new Object[] {"java/lang/Throwable"}));
        method.instructions.add(close(token, generation, gate, false));
        method.instructions.add(new InsnNode(ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, handler, handler, null));
        method.maxLocals = token + 2;
        return true;
    }

    private static boolean valid(MethodNode method, Loop loop, boolean positions) {
        // Ineligible if the body can be entered without fetching the current element, or if an
        // edge bypasses its close at the loop header/end. Never reuse a reassigned element slot.
        int head = method.instructions.indexOf(loop.header),
                entry = method.instructions.indexOf(loop.store),
                end = method.instructions.indexOf(loop.exit);
        if (end <= entry) return false;
        boolean usesSpatialKey = false;
        for (var h : method.tryCatchBlocks) {
            int from = method.instructions.indexOf(real(h.start)),
                    through = method.instructions.indexOf(real(h.end));
            int handler = method.instructions.indexOf(real(h.handler));
            if (from < end && (through < 0 || through > head) || handler >= head && handler < end)
                return false;
        }
        for (var n : method.instructions) {
            int index = method.instructions.indexOf(n);
            boolean inside = index > entry && index < end;
            if (positions
                    && n instanceof VarInsnNode v
                    && v.var <= 1
                    && v.getOpcode() >= ISTORE
                    && v.getOpcode() <= ASTORE) return false;
            if (positions && n instanceof IincInsnNode incr && incr.var <= 1) return false;
            if (n.getOpcode() == JSR
                    || n.getOpcode() == RET
                    || n instanceof TableSwitchInsnNode
                    || n instanceof LookupSwitchInsnNode) return false;
            if (n instanceof JumpInsnNode j) {
                int dest = method.instructions.indexOf(real(j.label));
                if (inside && (dest <= entry || dest >= end) && dest != head && dest != end)
                    return false;
                if (!inside && dest > head && dest < end) return false;
            }
            if (inside && n instanceof VarInsnNode v && v.var == loop.store.var) {
                if (v.getOpcode() != ALOAD) return false;
                if (next(n) instanceof MethodInsnNode m
                        && m.owner.equals(loop.type)
                        && m.desc.startsWith("()")
                        && (positions
                                ? PositionedNodes.positionGetter(m.desc)
                                : RegistryPortHosts.side(m.desc.substring(2))))
                    usesSpatialKey = true;
            }
        }
        return usesSpatialKey;
    }

    private static InsnList close(int token, long gen, Handle gate, boolean reset) {
        var insns = new InsnList();
        insns.add(new LdcInsnNode(gen));
        insns.add(new VarInsnNode(LLOAD, token));
        insns.add(new InsnNode(ICONST_0));
        insns.add(new InvokeDynamicInsnNode("locationExit", "(JJZ)V", gate));
        if (reset) {
            insns.add(new InsnNode(LCONST_0));
            insns.add(new VarInsnNode(LSTORE, token));
        }
        return insns;
    }

    private static boolean iterator(AbstractInsnNode n, String name, String desc) {
        return n instanceof MethodInsnNode m
                && m.getOpcode() == INVOKEINTERFACE
                && m.owner.equals("java/util/Iterator")
                && m.name.equals(name)
                && m.desc.equals(desc);
    }

    private static AbstractInsnNode next(AbstractInsnNode n) {
        return n == null ? null : real(n.getNext());
    }

    private static AbstractInsnNode real(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }
}
